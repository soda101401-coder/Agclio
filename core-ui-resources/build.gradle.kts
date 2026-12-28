plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.agclio.core.resources"
}

kotlin {
    jvmToolchain(21)
}
