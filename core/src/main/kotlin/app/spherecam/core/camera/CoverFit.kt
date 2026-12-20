package app.spherecam.core.camera

// Centering factor for cropping excess overflow evenly across both sides.
private const val HALF = 0.5f

data class CoverFit(
    val width: Float,
    val height: Float,
    val offsetX: Float,
    val offsetY: Float
)

/**
 * Computes center-cropped "cover" scaling matching [app.spherecam.core.capture.OverlayProjection.visibleTangents].
 */
object CoverFitMath {

    fun coverFit(
        viewW: Float,
        viewH: Float,
        contentW: Float,
        contentH: Float
    ): CoverFit {
        require(viewW.isFinite() && viewH.isFinite() && viewW > 0f && viewH > 0f) {
            "View dimensions must be positive: ${viewW}x${viewH}"
        }
        require(contentW.isFinite() && contentH.isFinite() && contentW > 0f && contentH > 0f) {
            "Content dimensions must be positive: ${contentW}x${contentH}"
        }
        val scale = maxOf(viewW / contentW, viewH / contentH)
        val width = contentW * scale
        val height = contentH * scale
        val offsetX = cleanZero((viewW - width) * HALF)
        val offsetY = cleanZero((viewH - height) * HALF)
        return CoverFit(
            width = width,
            height = height,
            offsetX = offsetX,
            offsetY = offsetY
        )
    }

    private fun cleanZero(v: Float): Float = if (v == -0f) 0f else v
}
