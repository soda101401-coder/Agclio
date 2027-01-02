plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.agclio.core.platform"
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":core-prefs"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.okhttp)
    implementation("com.k2fsa.sherpa.onnx:sherpa-onnx-static-link-onnxruntime:2.0.4@aar")
    implementation(libs.webrtc.android)
    implementation("com.github.mwiede:jsch:0.2.20")
    implementation("com.github.termux.termux-app:terminal-emulator:v0.118.3")
    implementation("org.apache.commons:commons-compress:1.26.1")
    implementation("org.tukaani:xz:1.9")
    implementation(libs.kotlinx.coroutines.core)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20250517")
    testImplementation("net.sf.kxml:kxml2:2.3.0")
}
