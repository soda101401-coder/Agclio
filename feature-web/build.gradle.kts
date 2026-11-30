plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.feature.web"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        minSdk = 37
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    testImplementation(libs.junit)
}
