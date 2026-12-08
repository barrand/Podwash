# R8 rules for the internal and release build types.
# Libraries that ship consumer rules (Media3, AndroidX, Room, WorkManager,
# kotlinx.serialization core, OkHttp) are not repeated here; the rules below
# cover reflection and JNI that R8 cannot see.

# Keep line numbers for Crashlytics/Play Console stack traces; hide file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# --- Vosk / JNA ---------------------------------------------------------------
# Vosk binds libvosk.so through JNA (Native.register on org.vosk.LibVosk).
# JNA looks up Java methods, fields, Structures and Callbacks by name from
# native code, so neither side may be renamed or removed. Neither the Vosk
# 0.3.75 AAR nor the JNA 5.18.1 AAR ships consumer rules. These follow the JNA
# FAQ ("JNA on Android"), widened from com.sun.jna.* to com.sun.jna.** so the
# ptr/ and other subpackages are covered too.
# :app:verify<Variant>R8Mapping fails the build if any of this is lost.
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
-keep class com.sun.jna.** { *; }
-keep class * extends com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keep class org.vosk.** { *; }

# --- WorkManager --------------------------------------------------------------
# WorkManager's consumer rules keep worker names only if R8 keeps the class.
# WorkManager re-creates a persisted request by its class name, so keep the
# analysis worker and its (Context, WorkerParameters) constructor even in a
# build where nothing in src/main enqueues it yet.
-keep class com.barrandfarm.podwash.analysis.work.EpisodeAnalysisWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# --- kotlinx.serialization ----------------------------------------------------
# The library ships rules for @Serializable classes; keep the generated
# serializer lookups for our own models in case of named-companion edge cases.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,Signature
-keepclassmembers @kotlinx.serialization.Serializable class com.barrandfarm.podwash.** {
    static ** Companion;
    *** Companion;
    static **$* *;
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class com.barrandfarm.podwash.**
-keep,includedescriptorclasses class <1>$$serializer { *; }

# --- Room ---------------------------------------------------------------------
# Room ships consumer rules for generated *_Impl classes; keep entity and DAO
# names stable so schema export and migration tests match release builds.
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep @androidx.room.Entity class * { *; }
-dontwarn androidx.room.paging.**

# --- Media3 -------------------------------------------------------------------
# Media3 ships consumer rules (including its reflective extension lookups).

# --- OkHttp (via :core) -------------------------------------------------------
-dontwarn okhttp3.internal.platform.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
