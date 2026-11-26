plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.core.bridge.api"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        minSdk = 37
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":core-domain"))
    testImplementation(libs.junit)
}
