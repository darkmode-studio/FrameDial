# ML Kit & Play Services
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.firebase.**

# Media3 ships its own consumer rules. Allow R8 to remove unused player code.

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**

# App models
-keep class com.darkmodestudio.framedial.engine.FrameDialNative { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
