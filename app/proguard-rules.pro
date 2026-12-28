# ProGuard & R8 optimization rules for Agclio

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepnames class kotlinx.serialization.PolymorphicSerializer
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
    @kotlinx.serialization.Serializable <fields>;
}

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Coil Image Loader
-dontwarn coil.**

# JSch SSH
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**

# Sora Editor
-keep class io.github.rosemoe.sora.** { *; }
-dontwarn io.github.rosemoe.sora.**

# Termux Terminal Emulator & JNI
-keep class com.termux.terminal.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Commons Compress & XZ
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-keep class org.apache.commons.compress.** { *; }
-keep class org.tukaani.xz.** { *; }

# JLaTeXMath
-dontwarn ru.noties.jlatexmath.**
-keep class ru.noties.jlatexmath.** { *; }

# JLaTeXMath core engine (org.scilab.forge.jlatexmath) —
# MacroInfo dispatches *_macro methods via java.lang.reflect.Method;
# R8 renaming these breaks \begin{aligned}, \begin{matrix}, etc.
-keep class org.scilab.forge.jlatexmath.** { *; }
-dontwarn org.scilab.forge.jlatexmath.**

# Guava ListenableFuture
-keep class com.google.common.util.concurrent.ListenableFuture { *; }
-dontwarn com.google.common.util.concurrent.**

# Android Architecture Components
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# Strip out Debug and Verbose logs from the release binary
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}
# WorkManager's Room database is created by reflection; R8 full mode strips its no-arg constructor.
-keep class * extends androidx.room.RoomDatabase { <init>(); }

# Shizuku instantiates this user service by name.
-keep class com.agclio.data.adb.ShizukuAutomationService { <init>(android.content.Context); }
-keep class com.agclio.data.adb.ShizukuShellService { <init>(android.content.Context); }
-keep class com.agclio.data.adb.ShizukuBackgroundDisplayService { <init>(android.content.Context); }
-keep class com.agclio.data.adb.ShizukuDocumentService { <init>(android.content.Context); }
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue

# sherpa-onnx Android JNI resolves Java classes/getters by their native names.
-keep class com.k2fsa.sherpa.onnx.** { *; }
