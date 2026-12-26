plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.core.bridge"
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
    implementation(project(":core-prefs"))
    api(project(":core-platform"))
    api(project(":protocol-agy-proto"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation("com.github.mwiede:jsch:0.2.20")
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Local JVM tests must not use the mock Android JSONObject that returns null.
    testImplementation("org.json:json:20250107")
}
