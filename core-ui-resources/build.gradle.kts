plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.core.resources"
}

kotlin {
    jvmToolchain(21)
}
