plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.agent.paseo"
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
    api(project(":core-agent-api"))
    api(project(":core-protocol"))
    implementation(project(":core-prefs"))
    implementation(project(":core-bridge-api"))
    implementation(project(":core-platform"))
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation(libs.kotlinx.coroutines.test)
}
