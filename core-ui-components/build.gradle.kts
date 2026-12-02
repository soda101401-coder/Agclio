plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.antigem.core.ui.components"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        minSdk = 37
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        if (providers.gradleProperty("android.experimental.enableScreenshotTest").orNull == "true") {
            // Layoutlib needs the linked dependency resource classes from the host test.
            val previewResourceClasses = project.files(
                providers.provider {
                    tasks.named("processDebugUnitTestResources").get()
                        .outputs.files.asFileTree.matching { include("**/R.jar") }
                }
            ).builtBy("processDebugUnitTestResources")
            screenshotTests.create("chatStyles") {
                engineVersion = "0.0.1-alpha16"
                targetVariants.add("debug")
                dependencies {
                    implementation(project.dependencies.platform(libs.androidx.compose.bom.get()))
                    implementation(libs.androidx.compose.ui.tooling)
                    runtimeOnly(previewResourceClasses)
                    implementation("com.android.tools.screenshot:screenshot-validation-api:0.0.1-alpha16")
                }
            }
        }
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
    api(project(":core-ui-theme"))
    api(project(":core-ui-resources"))
    api(project(":core-designsystem"))

    implementation(project(":core-engine"))
    implementation(project(":core-prefs"))
    implementation(project(":core-runtime"))
    implementation(project(":core-bridge"))
    implementation(project(":protocol-agy-proto"))

    val composeBom = platform(libs.androidx.compose.bom)
    api(composeBom)
    api(libs.androidx.compose.ui)
    api(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.24.0")
    implementation("ru.noties:jlatexmath-android:0.2.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    testImplementation(libs.junit)
}
