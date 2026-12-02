// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.android.library) apply false
  alias(libs.plugins.compose.compiler) apply false
  alias(libs.plugins.kotlin.serialization) apply false
  alias(libs.plugins.wire) apply false
}

// Align transitive library versions across all Gradle modules with the app's resolved classpath
// so every sub-module compiles and runs unit tests cleanly in offline mode.
val coroutinesCoreVersion = libs.versions.coroutinesCore.get()
val okhttpVersion = libs.versions.okhttp.get()
val androidxActivityVersion = libs.versions.androidxActivity.get()
val androidxLifecycleVersion = libs.versions.androidxLifecycle.get()

subprojects {
  configurations.configureEach {
    resolutionStrategy {
      force(
        "androidx.activity:activity:$androidxActivityVersion",
        "androidx.activity:activity-compose:$androidxActivityVersion",
        "androidx.activity:activity-ktx:$androidxActivityVersion",
        "androidx.annotation:annotation:1.10.0",
        "androidx.annotation:annotation-jvm:1.10.0",
        "androidx.appcompat:appcompat-resources:1.7.0",
        "androidx.collection:collection:1.6.0",
        "androidx.collection:collection-jvm:1.6.0",
        "androidx.lifecycle:lifecycle-runtime:$androidxLifecycleVersion",
        "androidx.lifecycle:lifecycle-common:$androidxLifecycleVersion",
        "androidx.lifecycle:lifecycle-common-jvm:$androidxLifecycleVersion",
        "androidx.navigationevent:navigationevent:1.1.1",
        "androidx.navigationevent:navigationevent-android:1.1.1",
        "com.squareup.okhttp3:okhttp:$okhttpVersion",
        "com.squareup.okhttp3:okhttp-android:$okhttpVersion",
        "com.squareup.okio:okio:3.18.2",
        "com.squareup.okio:okio-jvm:3.18.2",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesCoreVersion",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:$coroutinesCoreVersion"
      )
    }
  }
}
