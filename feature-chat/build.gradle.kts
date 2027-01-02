plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.agclio.feature.chat"
    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":core-domain"))
    api(project(":agent-providers"))
    api(project(":core-bridge"))
    api(project(":core-prefs"))
    api(project(":core-platform"))
    implementation(project(":core-voice"))
    implementation(project(":core-video"))

    implementation(project(":core-ui-components"))
    implementation(project(":core-designsystem"))
    implementation(project(":core-navigation"))
    implementation(project(":core-ui-resources"))
    implementation(project(":core-terminal-view"))
    implementation(project(":feature-workspace"))
    implementation(project(":feature-settings"))

    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.ui)
    debugImplementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation("io.coil-kt:coil-compose:2.7.0")

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20250107")
    testImplementation(libs.kotlinx.coroutines.test)
}
