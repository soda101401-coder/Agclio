plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.core.resources"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        minSdk = 37
    }
}

kotlin {
    jvmToolchain(21)
}
