plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.agent.providers"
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
    api(project(":core-bridge"))
    api(project(":core-prefs"))
    api(project(":core-platform"))
    implementation(project(":protocol-agy-proto"))
    api(project(":core-protocol"))
    implementation(project(":core-ui-resources"))
    implementation(project(":core-voice"))
    implementation(libs.androidx.lifecycle.viewmodel.core)
    implementation(libs.androidx.core.ktx)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    // Team admission writes and reads real JSON; mockable android.jar returns null from JSONObject.put.
    testImplementation("org.json:json:20250107")
}
