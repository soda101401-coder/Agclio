plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.core.network"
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
    implementation(project(":core-prefs"))
    implementation(libs.okhttp)
    implementation("com.github.mwiede:jsch:0.2.20")
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
