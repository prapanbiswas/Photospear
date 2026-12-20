# ProGuard / R8 keep rules for SphereCam release builds.
# Every rule is scoped tightly and documented with its concrete runtime reason.

# Emit a list of code stripped by R8 so release audits can verify JNI / IPC entry points were retained.
-printusage build/outputs/mapping/release/usage.txt

# Keep source file names and line numbers so R8 mapping.txt produces readable crash stack traces in Play Console.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Retain generic signatures and runtime annotations required by kotlinx.serialization generated serializers.
-keepattributes Signature,RuntimeVisibleAnnotations,InnerClasses,EnclosingMethod

# Keep generated serializer companions and serializer() lookup methods for @Serializable models.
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

# Keep Service IPC Handler/Messenger callbacks invoked by Android's Looper/Binder framework.
-keepclassmembers class app.spherecam.stitch.StitchClient$** extends android.os.Handler {
    public void handleMessage(android.os.Message);
}

# Native JNI bridge classes (NativeStitcher, NativeProgressListener, StitchService IPC) are retained via
# :stitcher/consumer-rules.pro automatically merged into release builds.
