package app.spherecam.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.core.session.SessionStatus
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.LocalSphereColors
import app.spherecam.ui.theme.SphereCamTheme

// Progress tenths divider: 1000 tenths == 100% (10 tenths per percent).
private const val TENTHS_PER_PERCENT = 10
private val StatusIconSize = 14.dp

private data class StatusChipVisual(
    val container: Color,
    val content: Color,
    val iconRes: Int,
    val label: String
)

@Composable
fun StatusChip(
    status: SessionStatus,
    progressTenths: Int,
    modifier: Modifier = Modifier
) {
    val sphereColors = LocalSphereColors.current
    val visual = when (status) {
        SessionStatus.DONE -> StatusChipVisual(
            container = sphereColors.doneContainer,
            content = sphereColors.doneContent,
            iconRes = R.drawable.ic_check,
            label = stringResource(R.string.status_done)
        )
        SessionStatus.STITCHING -> {
            val pct = (progressTenths / TENTHS_PER_PERCENT).coerceIn(0, 100)
            StatusChipVisual(
                container = sphereColors.workingContainer,
                content = sphereColors.workingContent,
                iconRes = R.drawable.ic_queue,
                label = stringResource(R.string.status_stitching_pct, pct)
            )
        }
        SessionStatus.QUEUED -> StatusChipVisual(
            container = sphereColors.workingContainer,
            content = sphereColors.workingContent,
            iconRes = R.drawable.ic_queue,
            label = stringResource(R.string.status_queued)
        )
        SessionStatus.CAPTURED -> StatusChipVisual(
            container = sphereColors.rawContainer,
            content = sphereColors.rawContent,
            iconRes = R.drawable.ic_sphere,
            label = stringResource(R.string.status_raw)
        )
        SessionStatus.CAPTURING -> StatusChipVisual(
            container = MaterialTheme.colorScheme.secondaryContainer,
            content = MaterialTheme.colorScheme.onSecondaryContainer,
            iconRes = R.drawable.ic_camera,
            label = stringResource(R.string.status_capturing)
        )
        SessionStatus.FAILED -> StatusChipVisual(
            container = MaterialTheme.colorScheme.errorContainer,
            content = MaterialTheme.colorScheme.onErrorContainer,
            iconRes = R.drawable.ic_warning,
            label = stringResource(R.string.status_failed)
        )
        SessionStatus.CANCELLED -> StatusChipVisual(
            container = MaterialTheme.colorScheme.errorContainer,
            content = MaterialTheme.colorScheme.onErrorContainer,
            iconRes = R.drawable.ic_warning,
            label = stringResource(R.string.status_cancelled)
        )
    }

    Surface(
        color = visual.container,
        contentColor = visual.content,
        shape = RoundedCornerShape(Dimens.RadiusSmall),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimens.Space8, vertical = Dimens.Space4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.Space4)
        ) {
            Icon(
                painter = painterResource(visual.iconRes),
                contentDescription = null,
                modifier = Modifier.size(StatusIconSize)
            )
            Text(
                text = visual.label,
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun StatusChipsLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface {
            Column(
                modifier = Modifier.padding(Dimens.Space12),
                verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                    StatusChip(SessionStatus.DONE, 1000)
                    StatusChip(SessionStatus.STITCHING, 640)
                    StatusChip(SessionStatus.QUEUED, 0)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                    StatusChip(SessionStatus.CAPTURED, 0)
                    StatusChip(SessionStatus.FAILED, 0)
                    StatusChip(SessionStatus.CANCELLED, 0)
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun StatusChipsDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            Column(
                modifier = Modifier.padding(Dimens.Space12),
                verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                    StatusChip(SessionStatus.DONE, 1000)
                    StatusChip(SessionStatus.STITCHING, 640)
                    StatusChip(SessionStatus.QUEUED, 0)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                    StatusChip(SessionStatus.CAPTURED, 0)
                    StatusChip(SessionStatus.FAILED, 0)
                    StatusChip(SessionStatus.CANCELLED, 0)
                }
            }
        }
    }
}
