plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.feature.workspace"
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
    api(project(":core-bridge"))

    implementation(project(":core-ui-components"))
    implementation(project(":core-ui-theme"))
    implementation(project(":core-ui-resources"))
    implementation(project(":core-prefs"))
    api(project(":core-runtime"))
    implementation(project(":core-device"))
    implementation(project(":core-designsystem"))
    implementation(project(":core-terminal-view"))

    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation("io.coil-kt:coil-compose:2.7.0")

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
