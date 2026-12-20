package app.spherecam.core.stitch

/**
 * Stitch pipeline stage identifiers, user-visible labels, and base progress weights (CONTRACT `jni_api`).
 */
enum class StitchStage(
    val id: Int,
    val label: String,
    val baseWeightPercent: Int
) {
    PREFLIGHT(id = 0, label = "Preparing", baseWeightPercent = 1),
    HDR_FUSE(id = 1, label = "Merging exposures", baseWeightPercent = 20),
    FEATURES(id = 2, label = "Extracting features", baseWeightPercent = 20),
    MATCHING(id = 3, label = "Matching neighbours", baseWeightPercent = 10),
    ALIGNMENT(id = 4, label = "Aligning 360° sphere", baseWeightPercent = 5),
    SEAMS(id = 5, label = "Balancing sun & shade", baseWeightPercent = 10),
    BLEND(id = 6, label = "Blending", baseWeightPercent = 40),
    ENCODE(id = 7, label = "Exporting JPEG", baseWeightPercent = 12),
    FINALIZE(id = 8, label = "Finishing", baseWeightPercent = 2);

    companion object {
        fun fromId(id: Int): StitchStage =
            entries.firstOrNull { it.id == id } ?: PREFLIGHT
    }
}
