package app.spherecam

/**
 * Compile-time feature toggles for staged capabilities across the 27-step build.
 */
object FeatureFlags {
    // Background :stitcher queue and native JNI stitch engine.
    const val STITCHING: Boolean = true

    // Pro HDR bracket capture and Mertens fusion.
    const val PRO_HDR: Boolean = true
}
