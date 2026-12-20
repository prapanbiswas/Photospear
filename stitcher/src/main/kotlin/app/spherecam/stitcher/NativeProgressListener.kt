package app.spherecam.stitcher

interface NativeProgressListener {
    /** Called from the native worker thread. Rate-limited natively to <= 10 calls/s. */
    fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int)
    fun onLog(level: Int, message: String)          // 0=DEBUG 1=INFO 2=WARN 3=ERROR
}
