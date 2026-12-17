import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

abstract class BuildRootUbuntuDriver : DefaultTask() {
    @get:InputFile abstract val sourceFile: RegularFileProperty
    @get:InputDirectory abstract val ndkDirectory: DirectoryProperty
    @get:OutputDirectory abstract val generatedJni: DirectoryProperty
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction fun build() {
        val toolchain = ndkDirectory.dir("toolchains/llvm/prebuilt/linux-x86_64/bin").get().asFile
        val compiler = toolchain.resolve("aarch64-linux-android35-clang")
        val output = generatedJni.file("arm64-v8a/libagclio_root_ubuntu.so").get().asFile
        check(compiler.canExecute()) { "The optional Root companion needs the Linux ARM64 Android NDK compiler." }
        output.parentFile.mkdirs()
        execOperations.exec {
            executable(compiler)
            args("-std=c17", "-Wall", "-Wextra", "-Werror", "-O2", "-fPIE", "-pie",
                "-Wl,-z,max-page-size=16384", sourceFile.get().asFile, "-o", output)
        }
    }
}

android {
    namespace = "ai.antigcn.rootchroot"
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "ai.antigcn.rootchroot"
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }
    // The PackageManager, not a writable app directory, installs the fixed driver.
    packaging { jniLibs.useLegacyPackaging = true }
    signingConfigs {
        create("release") {
            storeFile = System.getenv("ANTIGEM_KEYSTORE")?.trim()?.takeIf(String::isNotEmpty)?.let(::file)
                ?: rootProject.file("app/release.jks")
            storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: "UNCONFIGURED"
            keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: "antigem"
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
                ?: System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: "UNCONFIGURED"
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName("release") }
    }
}
androidComponents {
    beforeVariants(selector().withBuildType("debug")) { it.enable = false }
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.apply {
            enable = true
            includeAndroidResources = true
        }
    }
    val androidNdk = sdkComponents.ndkDirectory
    onVariants(selector().withBuildType("release")) { variant ->
        val driver = tasks.register<BuildRootUbuntuDriver>("compileFixedRootUbuntuDriver") {
            sourceFile.set(layout.projectDirectory.file("src/main/c/root_ubuntu.c"))
            ndkDirectory.set(androidNdk)
            generatedJni.set(layout.buildDirectory.dir("generated/rootDriver"))
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(driver, BuildRootUbuntuDriver::generatedJni)
    }
}
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":root-terminal-contract"))
    implementation(project(":core-platform"))
    implementation(project(":core-designsystem"))
    implementation(project(":core-terminal-view"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.core)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit)
}
