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
    minSdk { version = release(37) }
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
    }
}


rootProject.name = "Agclio"
include(":core-domain")
include(":core-protocol")
include(":protocol-agy-proto")
include(":core-ui-resources")
include(":core-agent-api")
include(":core-bridge-api")
include(":core-prefs")
include(":core-platform")
include(":core-designsystem")
include(":core-navigation")
include(":core-bridge")
include(":agent-paseo")
include(":agent-providers")
include(":core-ui-components")
include(":core-terminal-view")
include(":feature-workspace")
include(":feature-settings")
include(":feature-chat")
include(":feature-ide")
include(":app")
// am.apk (the `am` command's Java code) from the termux-am submodule (termux/TermuxAm), built for ai.antigem
include(":termux-am")
project(":termux-am").projectDir = file("termux-am-build")
