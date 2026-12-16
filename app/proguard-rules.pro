# ==============================================================================
# ArcMove v2.0.0 — R8 Full Mode / ProGuard Rules
# ==============================================================================
# Security strategy:
# - License, Ed25519 cryptography, device binding, and SecurePrefsManager are
#   INTENTIONALLY NOT kept so R8 obfuscates & repackages them aggressively.
# - Strip verbose/debug/info logs completely from release bytecode.
# - Keep only Android entry points, native JNI bindings, ONNX Runtime, ML Kit,
#   OkHttp/Okio, Kotlin Coroutines service loaders, and enum valueOf() contracts.
# ==============================================================================

-repackageclasses 'o'
-allowaccessmodification
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ------------------------------------------------------------------------------
# 1. Strip Log.v / Log.d / Log.i from release bytecode
# ------------------------------------------------------------------------------
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# ------------------------------------------------------------------------------
# 2. Android Components, Custom Views & ViewBinding
# ------------------------------------------------------------------------------
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider

-keep public class com.arcmove.app.overlay.ArrowOverlayView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

-keep class * implements androidx.viewbinding.ViewBinding {
    public static ** inflate(...);
    public static ** bind(...);
}

# ------------------------------------------------------------------------------
# 3. Native / JNI Methods (libstockfish.so, ONNX Runtime, ML Kit native bridges)
# ------------------------------------------------------------------------------
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# ------------------------------------------------------------------------------
# 4. Enums invoked via valueOf() / values() (PrefsManager & Vision)
# ------------------------------------------------------------------------------
-keepclassmembers enum com.arcmove.app.model.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

-keepclassmembers enum com.arcmove.app.vision.PieceType {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ------------------------------------------------------------------------------
# 5. ONNX Runtime Android (ai.onnxruntime)
# ------------------------------------------------------------------------------
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# ------------------------------------------------------------------------------
# 6. Google ML Kit Text Recognition & Play Services
# ------------------------------------------------------------------------------
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.** { *; }
-keep class com.google.android.odml.** { *; }
-keep class com.google.android.libraries.vision.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.android.odml.**
-dontwarn com.google.android.libraries.vision.**

# ------------------------------------------------------------------------------
# 7. OkHttp 4 & Okio (safe standard rules for optional TLS/JVM providers)
# ------------------------------------------------------------------------------
-keepattributes Signature
-keepattributes *Annotation*
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.**

# ------------------------------------------------------------------------------
# 8. Kotlin Coroutines ServiceLoader & FastServiceLoader
# ------------------------------------------------------------------------------
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.**
