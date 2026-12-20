# ProGuard / R8 keep rules for SphereCam release builds.
# Every rule is scoped tightly and documented with its concrete runtime reason.

# Emit a list of code stripped by R8 so release audits can verify JNI / IPC entry points were retained.
-printusage build/outputs/mapping/release/usage.txt

# Keep source file names and line numbers so R8 mapping.txt produces readable crash stack traces in Play Console.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Retain generic signatures and runtime annotations required by kotlinx.serialization generated serializers.
-keepattributes Signature,RuntimeVisibleAnnotations,InnerClasses,EnclosingMethod,AnnotationDefault,RuntimeVisibleParameterAnnotations

# Official kotlinx.serialization keep rules scoped to app.spherecam.** (covers :app, :core, and :stitcher).
-keepclassmembers class app.spherecam.** {
    *** Companion;
}
-keepclasseswithmembers class app.spherecam.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class app.spherecam.**
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class app.spherecam.**
-keepclassmembers class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class app.spherecam.**
-keepclassmembers class <1>$$serializer {
    static <1>$$serializer INSTANCE;
    kotlinx.serialization.descriptors.SerialDescriptor getDescriptor();
}
-keepclasseswithmembers,includedescriptorclasses class app.spherecam.** {
    public static kotlinx.serialization.KSerializer serializer(...);
}

# Keep ServiceLoader metadata implementations for kotlinx.coroutines on Android.
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Keep Service IPC Handler/Messenger callbacks invoked by Android's Looper/Binder framework.
-keepclassmembers class app.spherecam.stitch.StitchClient$** extends android.os.Handler {
    public void handleMessage(android.os.Message);
}

# Keep AndroidX Compose / Activity / Lifecycle / Navigation / DataStore entry points via their AAR consumer rules.
# Native JNI bridge classes (NativeStitcher, NativeProgressListener, StitchService IPC) are retained via
# :stitcher/consumer-rules.pro automatically merged into release builds.

