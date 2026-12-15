plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "ai.antigem.core.ui.components"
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
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":core-domain"))
    implementation(project(":core-ui-resources"))
    api(project(":core-designsystem"))

    implementation(project(":core-bridge"))
    implementation(project(":core-prefs"))
    implementation(project(":core-platform"))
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
    implementation(libs.androidx.activity.compose)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.24.0")
    implementation("ru.noties:jlatexmath-android:0.2.0")
    testImplementation(libs.junit)
}
