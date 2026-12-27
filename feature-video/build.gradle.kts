plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "ai.antigem.feature.video"
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":core-domain"))
    implementation(project(":core-video"))
    implementation(project(":core-designsystem"))
    implementation(project(":core-navigation"))
    implementation(project(":core-platform"))
    implementation(project(":core-ui-resources"))

    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.exoplayer)

    testImplementation(libs.junit)
}
