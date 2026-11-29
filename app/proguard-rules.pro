# R8 rules for the Drishya release build.
#
# Most libraries here (Firebase, ML Kit, Play Services, CameraX, Compose) ship their own
# consumer rules inside their AARs, so only the gaps are filled in below. Each block says
# why it exists — if you remove one, re-run `./gradlew :app:assembleRelease` AND test the
# feature on a device: R8 failures in reflection/JNI code compile fine and crash at runtime.

# Keep line numbers so release crash stack traces are readable (deobfuscate with
# app/build/outputs/mapping/release/mapping.txt).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ── TensorFlow Lite ──────────────────────────────────────────────────────────────────
# The native interpreter calls back into these Java classes by name over JNI. R8 cannot
# see those calls, so without this YOLO obstacle detection and MobileFaceNet face
# recognition load fine in debug and crash (or silently return nothing) in release.
-keep class org.tensorflow.lite.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
# Optional GPU / NNAPI delegate classes are referenced but not on the classpath.
-dontwarn org.tensorflow.lite.gpu.**
-dontwarn org.tensorflow.lite.nnapi.**

# ── ML Kit (text recognition, face detection, object detection) ─────────────────────
# Consumer rules cover the public API; the internal component registrar is discovered
# reflectively and has been stripped by R8 in some versions.
-keep class com.google.mlkit.common.internal.** { *; }
-dontwarn com.google.mlkit.**

# ── Firebase ─────────────────────────────────────────────────────────────────────────
# Callable function results are read as Map<String, Any?> (no POJO mapping), and
# Firestore documents are read with get("field"), so no model classes need keeping.
# If you ever switch to document.toObject(SomeClass::class.java), add:
#   -keep class com.example.drishya.data.** { <init>(); <fields>; }
-dontwarn com.google.firebase.**

# ── kotlinx.serialization (Navigation 3 keys in NavigationKeys.kt) ──────────────────
# The runtime ships rules for most cases; these cover @Serializable `data object`s,
# whose serializer lives on the object itself rather than a Companion.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers @kotlinx.serialization.Serializable class com.example.drishya.** {
    *** Companion;
    *** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.example.drishya.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ── Google Sign-In ───────────────────────────────────────────────────────────────────
-keep class com.google.android.gms.auth.api.signin.** { *; }
-dontwarn com.google.android.gms.**
