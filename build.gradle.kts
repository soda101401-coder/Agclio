// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.android.library) apply false
  alias(libs.plugins.compose.compiler) apply false
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.kotlin.serialization) apply false
  alias(libs.plugins.wire) apply false
}

// Align transitive library versions across all Gradle modules with the app's resolved classpath
// so every sub-module compiles and runs unit tests cleanly in offline mode.
val coroutinesCoreVersion = libs.versions.coroutinesCore.get()
val okhttpVersion = libs.versions.okhttp.get()
val androidxActivityVersion = libs.versions.androidxActivity.get()
val androidxLifecycleVersion = libs.versions.androidxLifecycle.get()

val androidxAnnotationVersion = libs.versions.androidxAnnotation.get()
val androidxAppcompatVersion = libs.versions.androidxAppcompat.get()
val androidxCollectionVersion = libs.versions.androidxCollection.get()
val androidxNavigationeventVersion = libs.versions.androidxNavigationevent.get()
val okioVersion = libs.versions.okio.get()

subprojects {
  // Shared Compose host-test convention. Keep specialized screenshot suites local.
  val module = this
  pluginManager.withPlugin("org.jetbrains.kotlin.plugin.compose") {
    module.extensions.configure<org.jetbrains.kotlin.compose.compiler.gradle.ComposeCompilerGradlePluginExtension> {
      stabilityConfigurationFiles.add(
        rootProject.layout.projectDirectory.file("compose-stability.conf")
      )
    }
  }
  pluginManager.withPlugin("com.android.library") {
    module.pluginManager.withPlugin("org.jetbrains.kotlin.plugin.compose") {
      module.extensions.configure<com.android.build.api.dsl.LibraryExtension> {
        testOptions {
          unitTests.isIncludeAndroidResources = true
          unitTests.isReturnDefaultValues = true
        }
      }
      module.extensions.configure<com.android.build.api.variant.LibraryAndroidComponentsExtension> {
        beforeVariants(selector().withBuildType("release")) { variant ->
          variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.apply {
            enable = true
            includeAndroidResources = true
          }
        }
      }
    }
  }

  configurations.configureEach {
    resolutionStrategy {
      force(
        "androidx.activity:activity:$androidxActivityVersion",
        "androidx.activity:activity-compose:$androidxActivityVersion",
        "androidx.activity:activity-ktx:$androidxActivityVersion",
        "androidx.annotation:annotation:$androidxAnnotationVersion",
        "androidx.annotation:annotation-jvm:$androidxAnnotationVersion",
        "androidx.appcompat:appcompat-resources:$androidxAppcompatVersion",
        "androidx.collection:collection:$androidxCollectionVersion",
        "androidx.collection:collection-jvm:$androidxCollectionVersion",
        "androidx.lifecycle:lifecycle-runtime:$androidxLifecycleVersion",
        "androidx.lifecycle:lifecycle-common:$androidxLifecycleVersion",
        "androidx.lifecycle:lifecycle-common-jvm:$androidxLifecycleVersion",
        "androidx.navigationevent:navigationevent:$androidxNavigationeventVersion",
        "androidx.navigationevent:navigationevent-android:$androidxNavigationeventVersion",
        "androidx.navigationevent:navigationevent-compose:$androidxNavigationeventVersion",
        "androidx.navigationevent:navigationevent-compose-android:$androidxNavigationeventVersion",
        "com.squareup.okhttp3:okhttp:$okhttpVersion",
        "com.squareup.okhttp3:okhttp-android:$okhttpVersion",
        "com.squareup.okio:okio:$okioVersion",
        "com.squareup.okio:okio-jvm:$okioVersion",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesCoreVersion",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:$coroutinesCoreVersion"
      )
    }
  }
}
