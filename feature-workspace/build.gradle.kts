plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.feature.workspace"
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":core-domain"))
    api(project(":core-bridge"))

    implementation(project(":core-ui-components"))
    implementation(project(":core-ui-resources"))
    implementation(project(":core-prefs"))
    api(project(":core-platform"))
    implementation(project(":core-designsystem"))
    implementation(project(":core-terminal-view"))

    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation("io.coil-kt:coil-compose:2.7.0")

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation("org.json:json:20250107")
}
