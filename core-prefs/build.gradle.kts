plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.core.prefs"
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
    api(project(":core-domain"))
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
