# Error reports carry class and method names; the names of an open-source app are no secret. Lines still need mapping.txt.
-dontobfuscate

# ---- kotlinx.serialization ----
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class io.github.stopthinkingman.kirok.**$$serializer { *; }
-keepclassmembers class io.github.stopthinkingman.kirok.** { *** Companion; }
-keepclasseswithmembers class io.github.stopthinkingman.kirok.** { kotlinx.serialization.KSerializer serializer(...); }
-keep @kotlinx.serialization.Serializable class io.github.stopthinkingman.kirok.** { *; }

# ---- OkHttp ----
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ---- Room (entities/DAO generated code) ----
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep @androidx.room.Entity class * { *; }

# ---- WorkManager workers are instantiated reflectively ----
-keep class * extends androidx.work.ListenableWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }

# ---- JNI: keep native method names ----
-keepclasseswithmembernames class * { native <methods>; }

# ---- sherpa-onnx (JNI classes accessed natively) ----
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class * { native <methods>; }

# Never log secrets: strip verbose/debug logging in release.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
