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

val androidxAnnotationVersion = libs.versions.androidxAnnotation.get()
val androidxAppcompatVersion = libs.versions.androidxAppcompat.get()
val androidxCollectionVersion = libs.versions.androidxCollection.get()
val androidxNavigationeventVersion = libs.versions.androidxNavigationevent.get()
val okioVersion = libs.versions.okio.get()

subprojects {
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
