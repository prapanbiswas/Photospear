package app.spherecam.ui.capture

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.spherecam.FeatureFlags
import app.spherecam.R
import app.spherecam.core.capture.CaptureTuning
import app.spherecam.core.capture.FinishReport
import app.spherecam.ui.components.PrimaryButton
import app.spherecam.ui.components.SecondaryButton
import app.spherecam.ui.theme.Dimens

private val MAX_CARD_WIDTH = 440.dp
private const val SCRIM_ALPHA = 0.72f

/**
 * Confirmation dialog shown when backing out of an active or incomplete capture session.
 */
@Composable
fun LeaveDialog(
    capturedCount: Int,
    onContinue: () -> Unit,
    onDiscard: () -> Unit,
    onFinish: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val canFinish = capturedCount >= CaptureTuning.MIN_FRAMES_TO_FINISH

    AlertDialog(
        onDismissRequest = onContinue,
        title = {
            Text(
                text = stringResource(R.string.capture_leave_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Text(
                text = stringResource(R.string.capture_leave_body, capturedCount),
                style = MaterialTheme.typography.bodyLarge
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.Space4)) {
                TextButton(
                    onClick = onDiscard,
                    modifier = Modifier.testTag("leave_discard_button")
                ) {
                    Text(
                        text = stringResource(R.string.capture_leave_discard),
                        color = colorScheme.error
                    )
                }
                if (canFinish) {
                    TextButton(
                        onClick = onFinish,
                        modifier = Modifier.testTag("leave_finish_button")
                    ) {
                        Text(
                            text = stringResource(R.string.capture_leave_finish),
                            color = colorScheme.primary
                        )
                    }
                }
                TextButton(
                    onClick = onContinue,
                    modifier = Modifier.testTag("leave_continue_button")
                ) {
                    Text(text = stringResource(R.string.capture_leave_continue))
                }
            }
        }
    )
}

/**
 * Bottom review panel presented when `finish(false)` detects missing sphere areas.
 */
@Composable
fun ReviewSheet(
    report: FinishReport,
    onCaptureMissing: () -> Unit,
    onFinishAnyway: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val missingAreas = maxOf(1, if (report.holes.isNotEmpty()) report.holes.size else report.missingNodeIds.size)

    Surface(
        shape = RoundedCornerShape(Dimens.RadiusLarge),
        color = colorScheme.surface.copy(alpha = 0.95f),
        border = BorderStroke(1.dp, colorScheme.outline),
        modifier = modifier
            .widthIn(max = MAX_CARD_WIDTH)
            .fillMaxWidth()
            .testTag("capture_review_sheet")
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space24),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
        ) {
            Text(
                text = stringResource(R.string.capture_review_title),
                style = MaterialTheme.typography.titleLarge,
                color = colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.capture_review_body, missingAreas),
                style = MaterialTheme.typography.bodyLarge,
                color = colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(Dimens.Space4))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space12)
            ) {
                SecondaryButton(
                    text = stringResource(R.string.capture_review_finish_anyway),
                    onClick = onFinishAnyway,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("review_finish_anyway_button")
                )
                PrimaryButton(
                    text = stringResource(R.string.capture_review_capture_missing),
                    onClick = onCaptureMissing,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("review_capture_missing_button")
                )
            }
        }
    }
}

/**
 * Completion card displayed after finalized capture writes to disk (`SAVED` stage).
 * Renders `"Stitch now"` ONLY when [FeatureFlags.STITCHING] is enabled.
 */
@Composable
fun SavedPanel(
    frameCount: Int,
    onOpenGallery: () -> Unit,
    onCaptureAgain: () -> Unit,
    onStitchNow: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background)
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(Dimens.RadiusLarge),
            color = colorScheme.surface,
            border = BorderStroke(1.dp, colorScheme.outline),
            modifier = Modifier
                .widthIn(max = MAX_CARD_WIDTH)
                .fillMaxWidth()
                .testTag("capture_saved_panel")
        ) {
            Column(
                modifier = Modifier.padding(Dimens.Space24),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    tint = colorScheme.primary,
                    modifier = Modifier.size(48.dp)
                )
                Text(
                    text = stringResource(R.string.capture_saved_title, frameCount),
                    style = MaterialTheme.typography.headlineSmall,
                    color = colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(
                        if (FeatureFlags.STITCHING) {
                            R.string.capture_saved_subtitle
                        } else {
                            R.string.capture_saved_subtitle_raw
                        }
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(Dimens.Space4))
                if (FeatureFlags.STITCHING && onStitchNow != null) {
                    PrimaryButton(
                        text = stringResource(R.string.capture_saved_stitch_now),
                        onClick = onStitchNow,
                        iconRes = R.drawable.ic_queue,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("saved_stitch_now_button")
                    )
                    SecondaryButton(
                        text = stringResource(R.string.capture_saved_open_gallery),
                        onClick = onOpenGallery,
                        iconRes = R.drawable.ic_gallery,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("saved_open_gallery_button")
                    )
                } else {
                    PrimaryButton(
                        text = stringResource(R.string.capture_saved_open_gallery),
                        onClick = onOpenGallery,
                        iconRes = R.drawable.ic_gallery,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("saved_open_gallery_button")
                    )
                }
                SecondaryButton(
                    text = stringResource(R.string.capture_saved_capture_again),
                    onClick = onCaptureAgain,
                    iconRes = R.drawable.ic_camera,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("saved_capture_again_button")
                )
            }
        }
    }
}

/**
 * Full-screen panel blocking Start when available free space is below [StoragePlan.requiredForCapture].
 */
@Composable
fun StorageBlockedPanel(
    freeBytes: Long,
    requiredBytes: Long,
    onOpenStorageSettings: () -> Unit,
    onCheckAgain: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val freeLabel = Formatter.formatShortFileSize(context, freeBytes)
    val neededLabel = Formatter.formatShortFileSize(context, requiredBytes)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background)
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(Dimens.RadiusLarge),
            color = colorScheme.surface,
            border = BorderStroke(1.dp, colorScheme.outline),
            modifier = Modifier
                .widthIn(max = MAX_CARD_WIDTH)
                .fillMaxWidth()
                .testTag("capture_storage_blocked_panel")
        ) {
            Column(
                modifier = Modifier.padding(Dimens.Space24),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    tint = colorScheme.error,
                    modifier = Modifier.size(48.dp)
                )
                Text(
                    text = stringResource(R.string.capture_storage_blocked_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(R.string.capture_storage_blocked_body, freeLabel, neededLabel),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(Dimens.Space4))
                PrimaryButton(
                    text = stringResource(R.string.capture_storage_open_settings),
                    onClick = onOpenStorageSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("storage_open_settings_button")
                )
                SecondaryButton(
                    text = stringResource(R.string.capture_storage_check_again),
                    onClick = onCheckAgain,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("storage_check_again_button")
                )
                TextButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("storage_back_button")
                ) {
                    Text(text = stringResource(R.string.action_back))
                }
            }
        }
    }
}

/**
 * Pause overlay shown mid-capture when free storage drops below 60 MB before firing a shot.
 */
@Composable
fun LowStoragePausedOverlay(
    capturedCount: Int,
    onFinish: () -> Unit,
    onOpenStorageSettings: () -> Unit,
    onResume: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val canFinish = capturedCount >= CaptureTuning.MIN_FRAMES_TO_FINISH

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background.copy(alpha = SCRIM_ALPHA))
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(Dimens.RadiusLarge),
            color = colorScheme.surface,
            border = BorderStroke(1.dp, colorScheme.outline),
            modifier = Modifier
                .widthIn(max = MAX_CARD_WIDTH)
                .fillMaxWidth()
                .testTag("capture_low_storage_paused")
        ) {
            Column(
                modifier = Modifier.padding(Dimens.Space24),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    tint = colorScheme.error,
                    modifier = Modifier.size(48.dp)
                )
                Text(
                    text = stringResource(R.string.capture_storage_almost_full),
                    style = MaterialTheme.typography.titleLarge,
                    color = colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(R.string.capture_storage_paused_body, capturedCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                if (canFinish) {
                    PrimaryButton(
                        text = stringResource(R.string.capture_leave_finish),
                        onClick = onFinish,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("low_storage_finish_button")
                    )
                }
                SecondaryButton(
                    text = stringResource(R.string.capture_storage_open_settings),
                    onClick = onOpenStorageSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("low_storage_settings_button")
                )
                TextButton(
                    onClick = onResume,
                    modifier = Modifier.testTag("low_storage_resume_button")
                ) {
                    Text(text = stringResource(R.string.capture_paused_resume))
                }
            }
        }
    }
}

/**
 * First-run coach overlay shown once (`capture_coach_seen`) explaining target dots, steady hold,
 * and horizon start.
 */
@Composable
fun CaptureCoachOverlay(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background.copy(alpha = SCRIM_ALPHA))
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(Dimens.RadiusLarge),
            color = colorScheme.surface,
            border = BorderStroke(1.dp, colorScheme.outline),
            modifier = Modifier
                .widthIn(max = MAX_CARD_WIDTH)
                .fillMaxWidth()
                .testTag("capture_coach_overlay")
        ) {
            Column(
                modifier = Modifier.padding(Dimens.Space24),
                verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
            ) {
                Text(
                    text = stringResource(R.string.capture_coach_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = colorScheme.onSurface
                )
                CoachStepRow(
                    title = stringResource(R.string.capture_coach_dots_title),
                    body = stringResource(R.string.capture_coach_dots_body)
                )
                CoachStepRow(
                    title = stringResource(R.string.capture_coach_hold_title),
                    body = stringResource(R.string.capture_coach_hold_body)
                )
                CoachStepRow(
                    title = stringResource(R.string.capture_coach_horizon_title),
                    body = stringResource(R.string.capture_coach_horizon_body)
                )
                PrimaryButton(
                    text = stringResource(R.string.capture_coach_got_it),
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("capture_coach_dismiss_button")
                )
            }
        }
    }
}

@Composable
private fun CoachStepRow(title: String, body: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(Dimens.Space12),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .padding(top = 6.dp)
                .size(8.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Overlay shown when lifecycle `ON_STOP` pauses sensor collection during an active capture.
 */
@Composable
fun PausedOverlay(
    onResume: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background.copy(alpha = SCRIM_ALPHA))
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(Dimens.RadiusLarge),
            color = colorScheme.surface,
            border = BorderStroke(1.dp, colorScheme.outline),
            modifier = Modifier.widthIn(max = MAX_CARD_WIDTH)
        ) {
            Column(
                modifier = Modifier.padding(Dimens.Space24),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
            ) {
                Text(
                    text = stringResource(R.string.capture_paused_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = colorScheme.onSurface
                )
                PrimaryButton(
                    text = stringResource(R.string.capture_paused_resume),
                    onClick = onResume,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("paused_resume_button")
                )
            }
        }
    }
}

/**
 * Full-screen orientation guard displayed when a tablet/foldable ignores the portrait lock.
 */
@Composable
fun PortraitGuardOverlay(
    isTabletGuard: Boolean = false,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background)
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimens.Space16),
            modifier = Modifier.widthIn(max = MAX_CARD_WIDTH)
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_sphere),
                contentDescription = null,
                tint = colorScheme.primary,
                modifier = Modifier.size(48.dp)
            )
            Text(
                text = stringResource(
                    if (isTabletGuard) R.string.capture_tablet_guard else R.string.capture_portrait_guard
                ),
                style = MaterialTheme.typography.titleLarge,
                color = colorScheme.onBackground,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("portrait_guard_message")
            )
        }
    }
}

/**
 * Full-screen progress scrim for `PREPARING` and `SAVING` transitions.
 */
@Composable
fun CaptureProgressOverlay(
    @StringRes labelRes: Int,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background.copy(alpha = SCRIM_ALPHA))
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
        ) {
            CircularProgressIndicator(color = colorScheme.primary)
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.bodyLarge,
                color = colorScheme.onBackground
            )
        }
    }
}

/**
 * Error card shown when required hardware (sensor/camera) or session initialization fails.
 */
@Composable
fun CaptureErrorPanel(
    @StringRes errorResId: Int,
    errorArg: String?,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val message = if (errorArg != null) {
        stringResource(errorResId, errorArg)
    } else {
        stringResource(errorResId)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colorScheme.background)
            .padding(Dimens.Space24),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(Dimens.RadiusLarge),
            color = colorScheme.surface,
            border = BorderStroke(1.dp, colorScheme.outline),
            modifier = Modifier.widthIn(max = MAX_CARD_WIDTH)
        ) {
            Column(
                modifier = Modifier.padding(Dimens.Space24),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    tint = colorScheme.error,
                    modifier = Modifier.size(48.dp)
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                PrimaryButton(
                    text = stringResource(R.string.action_retry),
                    onClick = onRetry,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("capture_error_retry_button")
                )
                SecondaryButton(
                    text = stringResource(R.string.action_back),
                    onClick = onBack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("capture_error_back_button")
                )
            }
        }
    }
}
