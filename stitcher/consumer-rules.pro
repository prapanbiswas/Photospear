# Consumer ProGuard / R8 rules merged automatically into any app depending on :stitcher.

# JNI entry point loaded by libspherecam_stitcher.so via RegisterNatives and System.loadLibrary.
-keep class app.spherecam.stitcher.NativeStitcher {
    native <methods>;
    static <clinit>();
}

# JNI callback interface invoked by native C++ code via GetMethodID("onProgress", ...) / GetMethodID("onLog", ...).
-keep interface app.spherecam.stitcher.NativeProgressListener {
    void onProgress(int, int, int, int);
    void onLog(int, java.lang.String);
}

# Keep concrete implementations of NativeProgressListener (including anonymous inner classes) so method names are not obfuscated.
-keep class * implements app.spherecam.stitcher.NativeProgressListener {
    public void onProgress(int, int, int, int);
    public void onLog(int, java.lang.String);
}

# Keep StitchService class name referenced from AndroidManifest.xml (isolated :stitcher process).
-keep public class app.spherecam.stitcher.StitchService {
    public <init>();
}

# Keep IPC Handler subclass callback invoked by Android Looper/Messenger across the :stitcher process boundary.
-keepclassmembers class app.spherecam.stitcher.StitchService$** extends android.os.Handler {
    public void handleMessage(android.os.Message);
}

# Keep IPC constants and serializable configuration classes used across JSON files and Bundle extras.
-keepclassmembers class app.spherecam.stitcher.ServiceIpc {
    public static final <fields>;
}
-keepclassmembers class app.spherecam.stitcher.StitchPrefsConfig { *; }
-keepclassmembers class app.spherecam.stitcher.GateStateRecord { *; }
