package app.spherecam.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.ui.components.SecondaryButton
import app.spherecam.ui.components.SphereGlyph
import app.spherecam.ui.components.SphereTopBar
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme

// Maximum readable width for placeholder description (340 dp).
private val MaxComingNextWidth = 340.dp
private val ComingNextGlyphSize = 96.dp

@Composable
fun ComingNextScreen(
    @StringRes titleRes: Int,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val title = stringResource(titleRes)
    Scaffold(
        topBar = {
            SphereTopBar(
                title = title,
                onBack = onBack
            )
        },
        modifier = modifier
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(Dimens.Space24),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Column(
                modifier = Modifier.widthIn(max = MaxComingNextWidth),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                SphereGlyph(modifier = Modifier.size(ComingNextGlyphSize))
                Spacer(modifier = Modifier.height(Dimens.Space24))
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(Dimens.Space8))
                Text(
                    text = stringResource(R.string.coming_next_body),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(Dimens.Space24))
                SecondaryButton(
                    text = stringResource(R.string.action_back),
                    onClick = onBack
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun ComingNextLightPreview() {
    SphereCamTheme(darkTheme = false) {
        ComingNextScreen(titleRes = R.string.nav_settings, onBack = {})
    }
}

@Preview(showBackground = true)
@Composable
private fun ComingNextDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        ComingNextScreen(titleRes = R.string.nav_settings, onBack = {})
    }
}
