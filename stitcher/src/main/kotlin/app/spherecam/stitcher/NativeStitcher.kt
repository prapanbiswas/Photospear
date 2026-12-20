package app.spherecam.stitcher

object NativeStitcher {
    init {
        System.loadLibrary("spherecam_stitcher")
    }

    external fun nativeVersion(): String
    external fun nativeSelfTest(): String
    external fun nativeStitch(requestJson: String, listener: NativeProgressListener): Int
    external fun nativeCancel()
}
