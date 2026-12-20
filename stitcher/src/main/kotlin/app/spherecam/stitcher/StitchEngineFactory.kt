package app.spherecam.stitcher

/**
 * Creates the production [StitchEngine] backed by the native OpenCV JNI stitcher library.
 */
object StitchEngineFactory {

    fun create(): StitchEngine = NativeStitchEngine()
}
