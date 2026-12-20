package app.spherecam.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme

// Geometric ratios for latitude/longitude ellipse radii inside the globe glyph.
private const val EQUATOR_RY_RATIO = 0.30f
private const val OUTER_LAT_RY_RATIO = 0.22f
private const val OUTER_LAT_RX_RATIO = 0.80f
private const val OUTER_LAT_OFFSET_RATIO = 0.45f
private const val MERIDIAN_RX_RATIO = 0.44f
private const val GLYPH_PADDING_RATIO = 0.10f

@Composable
fun SphereGlyph(
    modifier: Modifier = Modifier,
    primaryTint: Color = MaterialTheme.colorScheme.primary,
    lineTint: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
) {
    Canvas(modifier = modifier) {
        val diameter = size.minDimension * (1f - 2f * GLYPH_PADDING_RATIO)
        val radius = diameter / 2f
        val cx = size.width / 2f
        val cy = size.height / 2f
        val strokePx = (diameter * 0.045f).coerceIn(1.5f, 4f)

        // Outer sphere circle
        drawCircle(
            color = primaryTint,
            radius = radius,
            center = Offset(cx, cy),
            style = Stroke(width = strokePx)
        )

        // Equator ellipse
        val eqRy = radius * EQUATOR_RY_RATIO
        drawOval(
            color = lineTint,
            topLeft = Offset(cx - radius, cy - eqRy),
            size = Size(diameter, eqRy * 2f),
            style = Stroke(width = strokePx * 0.8f)
        )

        // Upper & lower latitude ellipses
        val latRx = radius * OUTER_LAT_RX_RATIO
        val latRy = radius * OUTER_LAT_RY_RATIO
        val latOffset = radius * OUTER_LAT_OFFSET_RATIO
        drawOval(
            color = lineTint,
            topLeft = Offset(cx - latRx, cy - latOffset - latRy),
            size = Size(latRx * 2f, latRy * 2f),
            style = Stroke(width = strokePx * 0.65f)
        )
        drawOval(
            color = lineTint,
            topLeft = Offset(cx - latRx, cy + latOffset - latRy),
            size = Size(latRx * 2f, latRy * 2f),
            style = Stroke(width = strokePx * 0.65f)
        )

        // Central meridian longitude ellipse
        val merRx = radius * MERIDIAN_RX_RATIO
        drawOval(
            color = lineTint,
            topLeft = Offset(cx - merRx, cy - radius),
            size = Size(merRx * 2f, diameter),
            style = Stroke(width = strokePx * 0.8f)
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SphereGlyphLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface {
            Box(modifier = Modifier.padding(Dimens.Space16)) {
                SphereGlyph(modifier = Modifier.size(64.dp))
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SphereGlyphDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            Box(modifier = Modifier.padding(Dimens.Space16)) {
                SphereGlyph(modifier = Modifier.size(64.dp))
            }
        }
    }
}
