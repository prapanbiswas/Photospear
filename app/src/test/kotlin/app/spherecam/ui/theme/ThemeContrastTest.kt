package app.spherecam.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class ThemeContrastTest {

    private fun relativeLuminance(color: Color): Double {
        fun channel(v: Float): Double {
            val c = v.toDouble()
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) +
            0.7152 * channel(color.green) +
            0.0722 * channel(color.blue)
    }

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test
    fun `all light and dark theme foreground-background pairs meet WCAG AA 4_5 to 1`() {
        val pairs = listOf(
            // Dark palette
            Triple("DarkOnBackground on DarkBackground", DarkOnBackground, DarkBackground),
            Triple("DarkOnSurface on DarkSurface", DarkOnSurface, DarkSurface),
            Triple("DarkOnSurfaceVariant on DarkSurface", DarkOnSurfaceVariant, DarkSurface),
            Triple("DarkOnSurfaceVariant on DarkSurfaceVariant", DarkOnSurfaceVariant, DarkSurfaceVariant),
            Triple("DarkOnSurfaceVariant on DarkBackground", DarkOnSurfaceVariant, DarkBackground),
            Triple("DarkPrimary on DarkBackground", DarkPrimary, DarkBackground),
            Triple("DarkPrimary on DarkSurface", DarkPrimary, DarkSurface),
            Triple("DarkOnPrimary on DarkPrimary", DarkOnPrimary, DarkPrimary),
            Triple("DarkOnPrimaryContainer on DarkPrimaryContainer", DarkOnPrimaryContainer, DarkPrimaryContainer),
            Triple("DarkSecondary on DarkSurface", DarkSecondary, DarkSurface),
            Triple("DarkOnSecondary on DarkSecondary", DarkOnSecondary, DarkSecondary),
            Triple("DarkOnSecondaryContainer on DarkSecondaryContainer", DarkOnSecondaryContainer, DarkSecondaryContainer),
            Triple("DarkError on DarkSurface", DarkError, DarkSurface),
            Triple("DarkOnError on DarkError", DarkOnError, DarkError),
            Triple("DarkOnErrorContainer on DarkErrorContainer", DarkOnErrorContainer, DarkErrorContainer),
            Triple("DarkDoneContent on DarkDoneContainer", DarkDoneContent, DarkDoneContainer),
            Triple("DarkWorkingContent on DarkWorkingContainer", DarkWorkingContent, DarkWorkingContainer),
            Triple("DarkRawContent on DarkRawContainer", DarkRawContent, DarkRawContainer),
            // Light palette
            Triple("LightOnBackground on LightBackground", LightOnBackground, LightBackground),
            Triple("LightOnSurface on LightSurface", LightOnSurface, LightSurface),
            Triple("LightOnSurfaceVariant on LightSurface", LightOnSurfaceVariant, LightSurface),
            Triple("LightOnSurfaceVariant on LightSurfaceVariant", LightOnSurfaceVariant, LightSurfaceVariant),
            Triple("LightOnSurfaceVariant on LightBackground", LightOnSurfaceVariant, LightBackground),
            Triple("LightPrimary on LightBackground", LightPrimary, LightBackground),
            Triple("LightPrimary on LightSurface", LightPrimary, LightSurface),
            Triple("LightOnPrimary on LightPrimary", LightOnPrimary, LightPrimary),
            Triple("LightPrimary on LightPrimaryContainer", LightPrimary, LightPrimaryContainer),
            Triple("LightOnPrimaryContainer on LightPrimaryContainer", LightOnPrimaryContainer, LightPrimaryContainer),
            Triple("LightSecondary on LightBackground", LightSecondary, LightBackground),
            Triple("LightSecondary on LightSurface", LightSecondary, LightSurface),
            Triple("LightOnSecondary on LightSecondary", LightOnSecondary, LightSecondary),
            Triple("LightOnSecondaryContainer on LightSecondaryContainer", LightOnSecondaryContainer, LightSecondaryContainer),
            Triple("LightError on LightBackground", LightError, LightBackground),
            Triple("LightError on LightSurface", LightError, LightSurface),
            Triple("LightOnError on LightError", LightOnError, LightError),
            Triple("LightOnErrorContainer on LightErrorContainer", LightOnErrorContainer, LightErrorContainer),
            Triple("LightDoneContent on LightDoneContainer", LightDoneContent, LightDoneContainer),
            Triple("LightWorkingContent on LightWorkingContainer", LightWorkingContent, LightWorkingContainer),
            Triple("LightRawContent on LightRawContainer", LightRawContent, LightRawContainer)
        )

        pairs.forEach { (label, fg, bg) ->
            val ratio = contrastRatio(fg, bg)
            assertTrue(
                "Contrast failed for $label: ${"%.2f".format(ratio)}:1 (< 4.5:1)",
                ratio >= 4.5
            )
        }
    }
}
