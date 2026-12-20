package app.spherecam.ui.components

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

val MAX_ADAPTIVE_CONTENT_WIDTH = 840.dp

private const val MEDIUM_WIDTH_BREAKPOINT_DP = 600
private const val EXPANDED_WIDTH_BREAKPOINT_DP = 840

enum class WindowWidthClass {
    COMPACT,
    MEDIUM,
    EXPANDED
}

@Composable
fun rememberWindowWidthClass(): WindowWidthClass {
    val widthDp = LocalConfiguration.current.screenWidthDp
    return widthClassForDp(widthDp)
}

fun widthClassForDp(widthDp: Int): WindowWidthClass = when {
    widthDp >= EXPANDED_WIDTH_BREAKPOINT_DP -> WindowWidthClass.EXPANDED
    widthDp >= MEDIUM_WIDTH_BREAKPOINT_DP -> WindowWidthClass.MEDIUM
    else -> WindowWidthClass.COMPACT
}

/**
 * Detects devices whose natural display orientation is landscape AND whose smallest width is
 * tablet-class (>= 600 dp), so Capture can display a clear phone-shaped-device guard on API 36+
 * where portrait orientation locks are ignored on large screens.
 */
fun isNaturalLandscapeTablet(
    context: Context,
    windowWidthDp: Int,
    windowHeightDp: Int,
    smallestScreenWidthDp: Int
): Boolean {
    if (smallestScreenWidthDp < MEDIUM_WIDTH_BREAKPOINT_DP) return false
    val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    val rotation = runCatching {
        displayManager?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
    }.getOrNull() ?: return false
    return isNaturalLandscapeFromRotation(
        rotation = rotation,
        width = windowWidthDp,
        height = windowHeightDp
    )
}

internal fun isNaturalLandscapeFromRotation(
    rotation: Int,
    width: Int,
    height: Int
): Boolean {
    if (width <= 0 || height <= 0 || width == height) return false
    val isRotated90or270 = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
    val isCurrentlyLandscape = width > height
    return if (isRotated90or270) !isCurrentlyLandscape else isCurrentlyLandscape
}
