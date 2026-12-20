package app.spherecam.core.stitch

/**
 * Error codes shared symmetrically across Kotlin and the native C++ stitcher (CONTRACT `jni_api`).
 */
enum class StitchErrorCode(val code: Int) {
    OK(0),
    CANCELLED(1),
    INVALID_REQUEST(2),
    IO_ERROR(3),
    NO_SPACE(4),
    BUDGET_INFEASIBLE(5),
    ALIGNMENT_FAILED(6),
    OUT_OF_MEMORY(7),
    INTERNAL_ERROR(8);

    companion object {
        fun fromCode(code: Int): StitchErrorCode =
            entries.firstOrNull { it.code == code } ?: INTERNAL_ERROR
    }
}
