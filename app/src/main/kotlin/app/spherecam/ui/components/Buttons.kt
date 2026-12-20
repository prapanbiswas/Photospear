package app.spherecam.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import app.spherecam.R
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme

@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes iconRes: Int? = null
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ),
        modifier = modifier.defaultMinSize(minHeight = Dimens.MinTouchTarget)
    ) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(Dimens.IconSize)
            )
            Spacer(modifier = Modifier.width(Dimens.Space8))
        }
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes iconRes: Int? = null
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        modifier = modifier.defaultMinSize(minHeight = Dimens.MinTouchTarget)
    ) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(Dimens.IconSize)
            )
            Spacer(modifier = Modifier.width(Dimens.Space8))
        }
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

@Preview(showBackground = true)
@Composable
private fun ButtonsLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface {
            Column(
                modifier = Modifier.padding(Dimens.Space16),
                verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                PrimaryButton(text = "Start capture", onClick = {}, iconRes = R.drawable.ic_camera)
                SecondaryButton(text = "Retry", onClick = {})
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun ButtonsDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            Column(
                modifier = Modifier.padding(Dimens.Space16),
                verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                PrimaryButton(text = "Start capture", onClick = {}, iconRes = R.drawable.ic_camera)
                SecondaryButton(text = "Retry", onClick = {})
            }
        }
    }
}
