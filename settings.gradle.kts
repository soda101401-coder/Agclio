pluginManagement {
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

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "Gemini"
include(":core-domain")
include(":protocol-paseo")
include(":protocol-acp")
include(":protocol-agy-proto")
include(":core-ui-resources")
include(":core-agent-api")
include(":core-bridge-api")
include(":core-prefs")
include(":core-runtime")
include(":core-device")
include(":core-ui-theme")
include(":core-designsystem")
include(":core-navigation")
include(":core-engine")
include(":core-network")
include(":feature-notes")
include(":feature-web")
include(":core-bridge")
include(":agent-paseo")
include(":agent-providers")
include(":core-ui-components")
include(":core-terminal-view")
include(":feature-files")
include(":feature-run")
include(":feature-browser")
include(":feature-miniapps")
include(":feature-settings")
include(":feature-chat")
include(":feature-ide")
include(":app")
// am.apk (the `am` command's Java code) from the termux-am submodule (termux/TermuxAm), built for ai.antigem
include(":termux-am")
project(":termux-am").projectDir = file("termux-am-build")
