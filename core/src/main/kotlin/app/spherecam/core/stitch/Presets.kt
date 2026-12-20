package app.spherecam.core.stitch

/**
 * Output resolution and JPEG compression bounds for photo sphere stitching.
 *
 *Note: Derived from project blueprint (8K high default, 12K studio cap, 4K sharing proxy)
 * and Prompt 05 acceptance bounds (STANDARD 85..100, STUDIO 95..100).
 */
enum class QualityPreset(
    val outputWidth: Int,
    val outputHeight: Int,
    val minQuality: Int,
    val maxQuality: Int,
    val defaultQuality: Int,
    val minRecommendedRamGb: Int
) {
    STANDARD(
        // 4K 2:1 equirectangular output for fast sharing.
        outputWidth = 4096,
        outputHeight = 2048,
        // Prompt 05 acceptance lower bound for STANDARD preset.
        minQuality = 85,
        // Maximum JPEG quality supported by libjpeg.
        maxQuality = 100,
        // Balanced sharing quality inside STANDARD 85..100 range.
        defaultQuality = 88,
        // Minimum device RAM (GB) for smooth 4K stitch.
        minRecommendedRamGb = 2
    ),
    BALANCED(
        // 6K 2:1 equirectangular intermediate preset.
        outputWidth = 6144,
        outputHeight = 3072,
        // Slightly tighter compression floor for 6K detail retention.
        minQuality = 88,
        // Maximum JPEG quality supported by libjpeg.
        maxQuality = 100,
        // Balanced quality inside 88..100 range.
        defaultQuality = 90,
        // Minimum device RAM (GB) for 6K stitch.
        minRecommendedRamGb = 2
    ),
    HIGH(
        // 8K 2:1 equirectangular output (blueprint target and CONTRACT nav_settings default).
        outputWidth = 8192,
        outputHeight = 4096,
        // High quality compression floor for 8K spheres.
        minQuality = 90,
        // Maximum JPEG quality supported by libjpeg.
        maxQuality = 100,
        // Default 8K JPEG quality inside 90..100 range.
        defaultQuality = 92,
        // Minimum device RAM (GB) for 8K stitch.
        minRecommendedRamGb = 3
    ),
    STUDIO(
        // 12K 2:1 equirectangular output (analysis report C9 maximum tier).
        outputWidth = 12288,
        outputHeight = 6144,
        // Prompt 05 acceptance lower bound for STUDIO preset.
        minQuality = 95,
        // Maximum JPEG quality supported by libjpeg.
        maxQuality = 100,
        // Archival default inside STUDIO 95..100 range.
        defaultQuality = 96,
        // Prompt 05 requirement note: Studio needs >= 3 GB free RAM.
        minRecommendedRamGb = 3
    );

    val totalPixels: Long
        get() = outputWidth.toLong() * outputHeight.toLong()
}
