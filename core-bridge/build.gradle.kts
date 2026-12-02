plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.core.bridge"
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
    api(project(":core-engine"))
    api(project(":core-prefs"))
    api(project(":core-network"))
    implementation(project(":core-bridge-api"))
    api(project(":core-runtime"))
    implementation(project(":core-device"))
    api(project(":protocol-agy-proto"))
    implementation(project(":core-ui-resources"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation("com.github.mwiede:jsch:0.2.20")
    implementation("org.apache.commons:commons-compress:1.26.1")
    implementation("org.tukaani:xz:1.9")
    testImplementation(libs.junit)
}
