package app.spherecam.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        trailing?.invoke()
    }
}

@Preview(showBackground = true)
@Composable
private fun SectionHeaderLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface { SectionHeader(title = "Recent spheres", modifier = Modifier.padding(Dimens.Space16)) }
    }
}

@Preview(showBackground = true)
@Composable
private fun SectionHeaderDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface { SectionHeader(title = "Recent spheres", modifier = Modifier.padding(Dimens.Space16)) }
    }
}
