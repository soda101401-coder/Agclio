// Derived from Kyant0/AndroidLiquidGlass 2.0.2 (Apache-2.0).
// Agclio: Android only; shared SDK and Compose versions, no publishing or desktop targets.
plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    alias(libs.plugins.compose.compiler)
}

kotlin {
    android {
        namespace = "com.kyant.backdrop"
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform(libs.androidx.compose.bom))
            implementation("androidx.compose.foundation:foundation")
            implementation("androidx.compose.ui:ui")
            implementation("androidx.compose.ui:ui-graphics")
            implementation("io.github.kyant0:shapes:1.2.1")
            implementation("org.jetbrains:annotations:26.1.0")
        }
    }
}
