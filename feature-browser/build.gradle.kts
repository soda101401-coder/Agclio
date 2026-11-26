plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.feature.browser"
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

    implementation(project(":core-ui-components"))
    implementation(project(":core-ui-theme"))
    implementation(project(":core-ui-resources"))
    implementation(project(":core-prefs"))
    implementation(project(":core-network"))
    implementation(project(":core-runtime"))
    implementation(project(":core-device"))
    implementation(project(":core-bridge"))
    implementation(project(":core-engine"))
    implementation(project(":feature-notes"))
    implementation(project(":feature-web"))

    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    testImplementation(libs.junit)
}
