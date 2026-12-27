pluginManagement {
    plugins {
        // Keep aligned with androidGradlePlugin in gradle/libs.versions.toml.
        id("com.android.settings") version "9.5.1" apply false
    }
    repositories {
        google {
            content {
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("com.android.settings")
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

android {
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    minSdk { version = release(35) }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
            }
        }
        mavenCentral()
        maven("https://jitpack.io")
        // Official sherpa-onnx maintainer AAR, pinned to the verified immutable HF revision.
        ivy {
            url = uri("https://huggingface.co/csukuangfj2/sherpa-onnx-libs/resolve/d2e4f6a8643cdea2dab344d7df59fbfc360788a8/android/aar/2.0.4")
            patternLayout { artifact("[artifact]-[revision].[ext]") }
            metadataSources { artifact() }
            content { includeModule("com.k2fsa.sherpa.onnx", "sherpa-onnx-static-link-onnxruntime") }
        }
    }
}


rootProject.name = "Agclio"
include(":core-domain")
include(":core-ui-resources")
include(":core-prefs")
include(":core-platform")
include(":core-voice")
include(":core-video")
include(":kyant-backdrop")
project(":kyant-backdrop").projectDir = file("third_party/backdrop")
include(":core-designsystem")
include(":core-navigation")
include(":core-bridge")
include(":agent-providers")
include(":core-ui-components")
include(":core-terminal-view")
include(":feature-workspace")
include(":feature-settings")
include(":feature-chat")
include(":feature-ide")
include(":feature-video")
include(":app")
