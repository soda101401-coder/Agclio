plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.core.prefs"
    // No module resources or resource-dependent host tests.
    androidResources.enable = false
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
