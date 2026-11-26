plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "ai.antigem.core.runtime"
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
    api(project(":core-prefs"))
    implementation(project(":core-network"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.okhttp)
    implementation("com.github.mwiede:jsch:0.2.20")
    implementation("com.github.termux.termux-app:terminal-emulator:v0.118.3")
    implementation("org.apache.commons:commons-compress:1.26.1")
    implementation("org.tukaani:xz:1.9")
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
