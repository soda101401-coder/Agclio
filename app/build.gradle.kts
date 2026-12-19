import groovy.json.JsonSlurper
import java.io.File
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.process.ExecOperations
import javax.inject.Inject

val privateDev = providers.environmentVariable("AGCLIO_PRIVATE_DEV").orNull == "true"
val versionFile = rootProject.file(if (privateDev) "version-dev.json" else "version.json")
require(!privateDev || versionFile.isFile) { "Missing private Dev version-dev.json" }
val parsedVersion = if (versionFile.exists()) {
    @Suppress("UNCHECKED_CAST")
    JsonSlurper().parseText(versionFile.readText()) as Map<String, Any>
} else {
    mapOf("version_code" to 1, "version_name" to "1.0.0")
}

val appVersionCode = (parsedVersion["version_code"] as? Number)?.toInt() ?: 1
val appVersionName = (parsedVersion["version_name"] as? String) ?: "1.0.0"

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

// The Android app ships only ARM64; Linux server artifacts have their own ABI build.
val targetAbi = (findProperty("abi") as String?)?.trim()?.ifEmpty { null } ?: "arm64"
require(targetAbi == "arm64") { "Only ARM64 APKs are supported" }
val isolatedRuntimePreview = findProperty("isolatedRuntimePreview") == "true"
val prootProfile = providers.gradleProperty("prootProfile").orElse("enhanced").get()
require(prootProfile in setOf("upstream", "enhanced")) { "Unknown PRoot source profile: $prootProfile" }
val prootCandidatePath = providers.gradleProperty("prootCandidateDir").orNull
val prootCandidateDigest = providers.gradleProperty("prootProvenanceSha256").orNull
val prootCandidateDir = prootCandidatePath?.let { path ->
    require(File(path).isAbsolute &&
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
val prootInputDir = prootCandidateDir ?: layout.buildDirectory.get().asFile.resolve("proot-source-not-staged")
val verifyProotCandidate = tasks.register<Exec>("verifyProotCandidate") {
    val sourceBundleStaged = prootCandidateDir != null
    doFirst {
        require(sourceBundleStaged) { "Build and stage the locked PRoot source bundle; no deb fallback" }
    }
    commandLine("python3", rootProject.file("scripts/verify-proot-bundle.py").absolutePath,
        prootInputDir.absolutePath, "--profile", prootProfile, "--provenance-sha256", prootCandidateDigest.orEmpty())
}
val rustRuntimeJniDir = providers.gradleProperty("rustRuntimeJniDir").orNull?.let { path ->
    rootProject.file(path).also { directory ->
        require(directory.resolve("arm64-v8a/libagclio_runtime_core.so").isFile) {
            "-PrustRuntimeJniDir requires a built ARM64 runtime core"
        }
    }
}

// Packaging records the verified checkout, not the remote main or a runtime-derived guess.
val sourceCommit = providers.environmentVariable("AGCLIO_SOURCE_COMMIT").orNull
    ?.takeIf { it.matches(Regex("[0-9a-f]{12}")) }.orEmpty()

val rustCodexPackaged = rustRuntimeJniDir?.resolve("arm64-v8a/libagclio_local_bridge.so")?.isFile == true

// One shared release keystore for CI and every local/agent checkout: an APK can only upgrade over the one
// already installed when both the applicationId and the signing certificate match. Resolution order:
// $ANTIGEM_KEYSTORE (absolute path, see docs/SIGNING.md), then app/release.jks.
// Defined outside android {} and kept as a plain path so the configuration cache can serialise it.
// No APK variant may silently fall back to Go. Keep IDE configuration usable;
// the currently delivered native runtime is ARM64 only.
// Gate actual APK consumers, not preBuild (which also runs for code-only tasks).
// These verification tasks have no outputs and therefore also run when the
// packaging task itself is UP-TO-DATE or restored from the build cache.
val runtimeCoreInput = rustRuntimeJniDir?.resolve("arm64-v8a/libagclio_runtime_core.so")
val localBridgeInput = rustRuntimeJniDir?.resolve("arm64-v8a/libagclio_local_bridge.so")
val crestLauncherInput = layout.buildDirectory.file("crest/jniLibs/arm64-v8a/libcrest_chroot.so").get().asFile
val burrowLauncherInput = layout.buildDirectory.file("burrow/jniLibs/arm64-v8a/libburrow.so").get().asFile
val enhancedSourceStaged = prootProfile == "enhanced" && prootCandidateDir != null
// Task actions read managed inputs, not the enclosing Gradle script.
abstract class VerifyNativeInputsTask : DefaultTask() {
    @get:Input abstract val formalRelease: Property<Boolean>
    @get:Input abstract val enhancedStaged: Property<Boolean>
    @get:Input abstract val runtimePath: Property<String>
    @get:Input abstract val bridgePath: Property<String>
    @get:Input abstract val crestPath: Property<String>
    @get:Input abstract val burrowPath: Property<String>

    private fun exists(path: String): Boolean = path.isNotEmpty() && File(path).isFile

    @TaskAction
    fun verify() {
        require(exists(runtimePath.get()) && exists(bridgePath.get())) {
            "Go-free APK builds require the ARM64 Rust Runtime and Local Bridge"
        }
        if (formalRelease.get()) {
            require(enhancedStaged.get()) {
                "Formal ARM64 release requires the locked enhanced PRoot source bundle"
            }
            require(exists(crestPath.get())) {
                "Formal ARM64 release requires the pinned Crest launcher"
            }
        }
        require(exists(burrowPath.get())) {
            "ARM64 APK builds require the locked experimental Burrow launcher"
        }
    }
}
// Both APK variants use the same managed inputs and task wiring.
listOf("Debug", "Release").forEach { variant ->
    val verifyNativeInputs = tasks.register<VerifyNativeInputsTask>("verify${variant}NativeInputs") {
        formalRelease.set(variant == "Release")
        enhancedStaged.set(enhancedSourceStaged)
        runtimePath.set(runtimeCoreInput?.absolutePath.orEmpty())
        bridgePath.set(localBridgeInput?.absolutePath.orEmpty())
        crestPath.set(crestLauncherInput.absolutePath)
        burrowPath.set(burrowLauncherInput.absolutePath)
    }
    val consumers = setOf("merge${variant}JniLibFolders", "merge${variant}NativeLibs",
        "merge${variant}Assets", "package$variant")
    tasks.configureEach {
        if (name in consumers) dependsOn(verifyNativeInputs, verifyProotCandidate)
    }
}
val releaseKeystorePath = System.getenv("ANTIGEM_KEYSTORE")?.trim()?.takeIf { it.isNotEmpty() }
    ?: file("release.jks").absolutePath

val chrootProp = (findProperty("chroot") as String?)?.trim()?.lowercase()?.ifEmpty { null }
require(chrootProp == null || chrootProp == "true" || chrootProp == "false") { "-Pchroot must be true or false, not $chrootProp" }
// Optional fast signed-release testing flag (never enabled for formal published releases).
val disableR8ForTesting = providers.gradleProperty("agclioDisableR8").orNull == "true"
// the APK's name suffix in a release: the in-app updater downloads the file of its own kind
val apkSuffix = if (chrootProp == "true") "-chroot" else ""
android {
    namespace = "ai.antigem"
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "ai.antigcn"
        minSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 28
        versionCode = appVersionCode
        versionName = appVersionName
        // The APK and its local runtime share the ARM64 ABI.
        ndk {
            abiFilters += "arm64-v8a"
        }
        buildConfigField("String", "TARGET_ABI", "\"$targetAbi\"")
        buildConfigField("String", "SOURCE_COMMIT", "\"$sourceCommit\"")
        // Preserve the legacy ARM64 update suffix for existing installations.
        buildConfigField("String", "APK_SUFFIX", "\"$apkSuffix\"")
    }

    if (privateDev) sourceSets.getByName("release").res.srcDir("src/privateDev/res")
    sourceSets.getByName("main").apply {
        assets.srcDir("src/abi/arm64/assets")
        jniLibs.srcDir(layout.buildDirectory.get().asFile.resolve("crest/jniLibs"))
        assets.srcDir(layout.buildDirectory.get().asFile.resolve("crest/assets"))
        jniLibs.srcDir(prootInputDir.resolve("jniLibs"))
        assets.srcDir(prootInputDir.resolve("assets"))
        jniLibs.srcDir(layout.buildDirectory.get().asFile.resolve("termux-jni/jniLibs"))
        jniLibs.srcDir(layout.buildDirectory.get().asFile.resolve("burrow/jniLibs"))
        assets.srcDir(layout.buildDirectory.get().asFile.resolve("burrow/assets"))
        rustRuntimeJniDir?.let { jniLibs.srcDir(it) }
    }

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
            buildConfigField("boolean", "RUST_CODEX_PACKAGED", rustCodexPackaged.toString())
        }
        release {
            buildConfigField("int", "BRIDGE_PORT", "1240")
            buildConfigField("int", "HUB_PORT", "1241")
            buildConfigField("int", "BROWSER_MCP_PORT", "8769")
            buildConfigField("boolean", "RUST_CODEX_PACKAGED", rustCodexPackaged.toString())
            isMinifyEnabled = !disableR8ForTesting
            isShrinkResources = !disableR8ForTesting
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    base {
        // Preserve historical ARM64 artifact names.
        archivesName.set("Agclio$apkSuffix")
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
        excludes += "**/libagclio_codex_cloud.so"
        pickFirsts += "lib/arm64-v8a/libtermux.so"
        useLegacyPackaging = true
        keepDebugSymbols += setOf("**/libcrest_chroot.so", "**/libagclio_proot*.so", "**/libburrow.so", "**/libtermux.so")
        if (rustRuntimeJniDir != null) keepDebugSymbols += setOf("**/libagclio_runtime_core.so", "**/libagclio_local_bridge.so")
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
        // AGP 9.5 Compose Preview requires the unit-test resource APK.
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
  implementation(project(":core-domain"))
  implementation(project(":core-protocol"))
  implementation(project(":protocol-agy-proto"))
  implementation(project(":core-ui-resources"))
  implementation(project(":core-prefs"))
  implementation(project(":core-platform"))
  implementation(project(":core-voice"))
  implementation("com.github.mwiede:jsch:0.2.20")
  implementation(project(":core-designsystem"))
  implementation(project(":core-navigation"))
  implementation(project(":core-bridge"))
  implementation(project(":agent-paseo"))
  implementation(project(":agent-providers"))
  implementation(project(":core-ui-components"))
  implementation(project(":core-terminal-view"))
  implementation(project(":feature-workspace"))
  implementation(project(":feature-settings"))
  implementation(project(":feature-chat"))
  implementation(project(":feature-ide"))

  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.profileinstaller)
  implementation("androidx.work:work-runtime-ktx:2.10.0")

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Networking and Serialization
  implementation(libs.okhttp)
  implementation(libs.kotlinx.serialization.json)

  // Image Loading (Coil for Markdown Images and IDE Asset Viewer)
  implementation("io.coil-kt:coil-compose:2.7.0")
  implementation("io.coil-kt:coil-svg:2.7.0")

  implementation("com.google.guava:listenablefuture:1.0")

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
}

// Wire Protobuf & gRPC generation now lives in :protocol-agy-proto

// Remove the generated files left in the source tree by older builds before merging assets.
val deleteLegacyPackagedAssets = tasks.register<Delete>("deleteLegacyPackagedAssets") {
  val bin = layout.projectDirectory.dir("src/main/assets/bin")
  delete(
    listOf("agy_ide_bridge", "agy_ide_bridge.xz", "agy_ide_bridge.sha256", "agy_ide_bridge_linux", "agy_ide_bridge_linux.xz")
      .map { bin.file(it) },
    listOf("backup_bootstrap", "backup_chats", "restore_chats", "backup_projects", "restore_projects", "git_clone", "paseo-team")
      .map { bin.file(it) },
  )
}

abstract class PackagedAssetsTask : Sync() {
  @get:OutputDirectory
  abstract val assetDirectory: DirectoryProperty

  init {
    into(assetDirectory)
  }
}


val packagedAssets = tasks.register<PackagedAssetsTask>("packageSharedGeneratedAssets") {
    dependsOn(deleteLegacyPackagedAssets)
    assetDirectory.set(layout.buildDirectory.dir("generated/shared-packaged-assets"))
    from(rootProject.layout.projectDirectory.dir("scripts")) {
        include(
            "paseo-team.sh",
        )
        rename { it.removeSuffix(".sh") }
        into("bin")
    }
}

abstract class CompileRootUbuntuDriver : DefaultTask() {
    @get:InputFile abstract val driverSource: RegularFileProperty
    @get:InputFile abstract val compiler: RegularFileProperty
    @get:Input abstract val outputName: Property<String>
    @get:OutputDirectory abstract val driverJni: DirectoryProperty
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction fun compile() {
        val output = driverJni.file("arm64-v8a/${outputName.get()}").get().asFile
        output.parentFile.mkdirs()
        execOperations.exec {
            executable(compiler.get().asFile)
            args("-std=c17", "-Wall", "-Wextra", "-Werror", "-O2", "-fPIE", "-pie",
                "-Wl,-z,max-page-size=16384", driverSource.get().asFile, "-o", output)
        }
    }
}

androidComponents {
    val arm64Clang = sdkComponents.ndkDirectory.map {
        it.file("toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android35-clang")
    }
    // AGP 9.5 realizes Compose Preview for release as well as debug.
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.apply {
            enable = true
            includeAndroidResources = true
        }
    }
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(packagedAssets, PackagedAssetsTask::assetDirectory)
        val target = variant.name.replaceFirstChar { it.uppercaseChar() }
        val driver = tasks.register<CompileRootUbuntuDriver>("compile${target}RootUbuntuDriver") {
            driverSource.set(layout.projectDirectory.file("src/main/c/root_ubuntu.c"))
            compiler.set(arm64Clang)
            outputName.set("libagclio_root_ubuntu.so")
            driverJni.set(layout.buildDirectory.dir("generated/rootUbuntuJni/${variant.name}"))
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(driver, CompileRootUbuntuDriver::driverJni)
        val chrootDriver = tasks.register<CompileRootUbuntuDriver>("compile${target}RootChrootDriver") {
            driverSource.set(layout.projectDirectory.file("src/main/c/root_chroot.c"))
            compiler.set(arm64Clang)
            outputName.set("libagclio_root_chroot.so")
            driverJni.set(layout.buildDirectory.dir("generated/rootChrootJni/${variant.name}"))
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(chrootDriver, CompileRootUbuntuDriver::driverJni)


        // Debug/preview builds install alongside the signed release.
        if (variant.buildType == "debug") {
            variant.applicationId.set(if (isolatedRuntimePreview) "ai.antexec" else "ai.antidev")
        }



    }
}
