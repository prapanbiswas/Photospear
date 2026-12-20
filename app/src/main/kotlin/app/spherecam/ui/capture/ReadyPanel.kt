package app.spherecam.ui.capture

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.ui.components.PrimaryButton
import app.spherecam.ui.theme.Dimens

private val MAX_PANEL_WIDTH = 520.dp
private const val PANEL_ALPHA = 0.92f

/**
 * Bottom briefing card shown in `READY` stage over the live preview grid before capture starts
 * or when re-aligning an interrupted capture session.
 */
@Composable
fun ReadyPanel(
    canStart: Boolean,
    isResuming: Boolean = false,
    resumedCapturedCount: Int = 0,
    resumedPlannedCount: Int = 0,
    onStart: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(Dimens.RadiusLarge),
        color = colorScheme.surface.copy(alpha = PANEL_ALPHA),
        border = BorderStroke(1.dp, colorScheme.outline),
        modifier = modifier
            .widthIn(max = MAX_PANEL_WIDTH)
            .fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space24),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
        ) {
            if (isResuming) {
                Text(
                    text = stringResource(
                        R.string.capture_resume_title,
                        resumedCapturedCount,
                        resumedPlannedCount
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    color = colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.capture_resume_aim_hint),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colorScheme.primary,
                    modifier = Modifier.testTag("ready_resume_aim_hint")
                )
            } else {
                Text(
                    text = stringResource(R.string.capture_ready_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = colorScheme.onSurface
                )

                InstructionLine(text = stringResource(R.string.capture_ready_tip_1))
                InstructionLine(text = stringResource(R.string.capture_ready_tip_2))
                InstructionLine(text = stringResource(R.string.capture_ready_tip_3))
            }

            if (!canStart) {
                Text(
                    text = stringResource(R.string.capture_ready_aim_horizon),
                    style = MaterialTheme.typography.labelLarge,
                    color = colorScheme.secondary,
                    modifier = Modifier.testTag("ready_aim_horizon_hint")
                )
            }

            Spacer(modifier = Modifier.height(Dimens.Space4))

            PrimaryButton(
                text = stringResource(
                    if (isResuming) {
                        R.string.capture_resume_confirm_direction
                    } else {
                        R.string.capture_ready_start
                    }
                ),
                onClick = onStart,
                enabled = canStart,
                iconRes = R.drawable.ic_camera,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ready_start_button")
            )
        }
    }
}

@Composable
private fun InstructionLine(text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
