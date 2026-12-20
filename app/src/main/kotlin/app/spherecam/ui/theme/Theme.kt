package app.spherecam.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class SphereStatusColors(
    val doneContainer: Color,
    val doneContent: Color,
    val workingContainer: Color,
    val workingContent: Color,
    val rawContainer: Color,
    val rawContent: Color
)

val LocalSphereColors = staticCompositionLocalOf {
    SphereStatusColors(
        doneContainer = DarkDoneContainer,
        doneContent = DarkDoneContent,
        workingContainer = DarkWorkingContainer,
        workingContent = DarkWorkingContent,
        rawContainer = DarkRawContainer,
        rawContent = DarkRawContent
    )
}

private val DarkColorScheme = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkSecondary,
    onSecondary = DarkOnSecondary,
    secondaryContainer = DarkSecondaryContainer,
    onSecondaryContainer = DarkOnSecondaryContainer,
    error = DarkError,
    onError = DarkOnError,
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkOnErrorContainer,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    outline = DarkOutline
)

private val LightColorScheme = lightColorScheme(
    primary = LightPrimary,
    onPrimary = LightOnPrimary,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightSecondary,
    onSecondary = LightOnSecondary,
    secondaryContainer = LightSecondaryContainer,
    onSecondaryContainer = LightOnSecondaryContainer,
    error = LightError,
    onError = LightOnError,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightOnErrorContainer,
    background = LightBackground,
    onBackground = LightOnBackground,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    outline = LightOutline
)

@Composable
fun SphereCamTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val statusColors = if (darkTheme) {
        SphereStatusColors(
            doneContainer = DarkDoneContainer,
            doneContent = DarkDoneContent,
            workingContainer = DarkWorkingContainer,
            workingContent = DarkWorkingContent,
            rawContainer = DarkRawContainer,
            rawContent = DarkRawContent
        )
    } else {
        SphereStatusColors(
            doneContainer = LightDoneContainer,
            doneContent = LightDoneContent,
            workingContainer = LightWorkingContainer,
            workingContent = LightWorkingContent,
            rawContainer = LightRawContainer,
            rawContent = LightRawContent
        )
    }

    CompositionLocalProvider(LocalSphereColors provides statusColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = SphereTypography,
            content = content
        )
    }
}
