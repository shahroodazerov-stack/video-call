# Phase 191: R8 full-mode rules for :app (android.enableR8.fullMode=true in gradle.properties).
# Library-provided consumer rules (Hilt, Room, OkHttp, Tink, Play services, LiveKit) still apply; the rules below
# cover what full mode strips anyway: JNI peers, reflective providers, protobuf-lite field access and
# kotlinx-serialization companions. scripts/verify_release_shrinking.py checks the result after assembleRelease.

# ---- Crash diagnostics (phase 193): readable, retraceable stack frames without the original file names ----
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,Exceptions
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-renamesourcefileattribute SourceFile

# ---- JNI: every class declaring native methods keeps its name and native signatures ----
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# ---- kotlinx.serialization (navigation routes, wire DTOs, crash reports) ----
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$* Companion;
}
-if @kotlinx.serialization.internal.NamedCompanion class *
-keepclassmembernames class * {
    static <1> *;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-dontnote kotlinx.serialization.**
-dontwarn kotlinx.serialization.internal.ClassValueReferences

# ---- Protobuf lite (Aether wire schema, LiveKit signalling, Tink keysets): fields are read reflectively ----
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}

# ---- Room / SQLCipher: generated databases are instantiated by name; SQLCipher's JNI calls back into Java ----
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep class net.zetetic.database.** { *; }

# ---- LiveKit / libwebrtc: the native library resolves Java peers (callbacks, codecs, observers) by name.
# LiveKit relocates libwebrtc to livekit.org.webrtc and its protobuf signalling models to livekit.* ----
-keep class livekit.** { *; }

# ---- Cronet (Play services provider loaded reflectively; API classes are called from native code) ----
-keep class org.chromium.net.** { *; }
-keep class com.google.android.gms.net.** { *; }

# ---- Vosk on JNA: JNA maps Java structures and callbacks onto native symbols by name ----
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class org.vosk.** { *; }

# ---- Tink: key managers and key templates are registered and looked up by type URL ----
-keep class com.google.crypto.tink.proto.** { *; }


# JNA's optional AWT window-id helpers (Native$AWT) are never reached on Android.
-dontwarn java.awt.**

# ---- LiveKit was compiled against OkHttp 4: OkHttpCallExtKt.executeAsync closes a response through
# okhttp3.internal.Util on its cancellation path, a class OkHttp 5 no longer ships. Only that error path refers to it.
-dontwarn okhttp3.internal.Util

# Only these annotated methods are visible to the signed, bundled room interface.
-keepclassmembers class com.aether.app.RoomActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
