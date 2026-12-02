plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.feature.ide"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        minSdk = 37
    }
    testOptions {
        // Compose Preview needs the compiled host-test resource APK.
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.apply {
            enable = true
            includeAndroidResources = true
        }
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
    implementation(project(":core-runtime"))
    implementation(project(":core-bridge"))
    implementation(project(":core-terminal-view"))
    implementation(project(":feature-files"))
    implementation(project(":feature-run"))

    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    // Pin published upstream artifacts; TextMate was never wired into the editor.
    implementation("io.github.rosemoe:editor:0.24.7")
    implementation("io.github.rosemoe:language-java:0.24.6")
    testImplementation(libs.junit)
}
