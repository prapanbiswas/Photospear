package app.spherecam.ui.capture

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.core.capture.CaptureHint
import app.spherecam.core.capture.CaptureTuning
import app.spherecam.core.capture.CaptureWarningType
import app.spherecam.core.grid.CoverageHole
import app.spherecam.core.grid.GridPlan
import app.spherecam.ui.theme.Dimens

// Touch target and shutter button sizing per Prompt 09 Section 5.7.
private val SHUTTER_BUTTON_SIZE = 72.dp
private val SHUTTER_ICON_SIZE = 34.dp
private val HUD_PILL_ALPHA = 0.84f
private val MAX_HUD_WIDTH = 560.dp
private const val HINT_ANIM_MS = 160

private data class HudSnapshotSummary(
    val capturedCount: Int,
    val plannedCount: Int,
    val hint: CaptureHint,
    val canUndo: Boolean,
    val canFinish: Boolean
)

/**
 * Top and bottom capture HUD bars displaying close, frame counter pill, [CoverageMiniMap],
 * TalkBack-polite guidance hint pill, dismissible warning banner, Undo, 72 dp manual shutter,
 * and Done controls with TalkBack state descriptions.
 */
@Composable
fun CaptureHud(
    hotFrameState: State<HotFrame>,
    plan: GridPlan?,
    startHeadingDeg: Double,
    holes: List<CoverageHole>,
    showBottomControls: Boolean,
    reduceMotion: Boolean = false,
    hdrEnabled: Boolean = false,
    activeWarnings: List<CaptureWarningType> = emptyList(),
    batteryPercent: Int? = null,
    onDismissWarnings: () -> Unit = {},
    onClose: () -> Unit,
    onUndo: () -> Unit,
    onManualShutter: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val defaultTotal = plan?.nodes?.size ?: 0
    val hudSummary by remember(hotFrameState, defaultTotal) {
        derivedStateOf {
            val ui = hotFrameState.value.capture?.ui
            HudSnapshotSummary(
                capturedCount = ui?.capturedCount ?: 0,
                plannedCount = ui?.plannedCount ?: defaultTotal,
                hint = ui?.hint ?: CaptureHint.MOVE_TO_TARGET,
                canUndo = ui?.canUndo ?: false,
                canFinish = ui?.canFinish ?: false
            )
        }
    }

    val colorScheme = MaterialTheme.colorScheme

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(Dimens.Space16)
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = MAX_HUD_WIDTH)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Surface(
                    shape = CircleShape,
                    color = colorScheme.surface.copy(alpha = HUD_PILL_ALPHA),
                    border = BorderStroke(1.dp, colorScheme.outline)
                ) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier
                            .size(Dimens.MinTouchTarget)
                            .testTag("capture_close_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.capture_close_cd),
                            tint = colorScheme.onSurface
                        )
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val counterAnnouncement = stringResource(
                            R.string.capture_progress_announcement,
                            hudSummary.capturedCount,
                            hudSummary.plannedCount
                        )
                        Surface(
                            shape = RoundedCornerShape(Dimens.RadiusLarge),
                            color = colorScheme.surface.copy(alpha = HUD_PILL_ALPHA),
                            border = BorderStroke(1.dp, colorScheme.outline)
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.capture_counter_format,
                                    hudSummary.capturedCount,
                                    hudSummary.plannedCount
                                ),
                                style = MaterialTheme.typography.titleMedium,
                                color = colorScheme.onSurface,
                                modifier = Modifier
                                    .padding(horizontal = Dimens.Space16, vertical = Dimens.Space8)
                                    .semantics {
                                        contentDescription = counterAnnouncement
                                        if (showBottomControls) {
                                            liveRegion = LiveRegionMode.Polite
                                        }
                                    }
                                    .testTag("capture_counter_pill")
                            )
                        }
                        if (hdrEnabled) {
                            Surface(
                                shape = RoundedCornerShape(Dimens.RadiusLarge),
                                color = colorScheme.tertiaryContainer.copy(alpha = HUD_PILL_ALPHA),
                                border = BorderStroke(1.dp, colorScheme.outline)
                            ) {
                                Text(
                                    text = stringResource(R.string.capture_hdr_chip),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colorScheme.onTertiaryContainer,
                                    modifier = Modifier
                                        .padding(horizontal = Dimens.Space12, vertical = Dimens.Space8)
                                        .testTag("capture_hdr_chip")
                                )
                            }
                        }
                    }

                    if (showBottomControls) {
                        Spacer(modifier = Modifier.height(Dimens.Space8))
                        HintPill(hint = hudSummary.hint, reduceMotion = reduceMotion)
                    }
                }

                CoverageMiniMap(
                    hotFrameState = hotFrameState,
                    plan = plan,
                    startHeadingDeg = startHeadingDeg,
                    holes = holes
                )
            }

            if (showBottomControls && activeWarnings.isNotEmpty()) {
                Spacer(modifier = Modifier.height(Dimens.Space8))
                CaptureWarningsBanner(
                    warnings = activeWarnings,
                    batteryPercent = batteryPercent,
                    onDismiss = onDismissWarnings
                )
            }
        }

        if (showBottomControls) {
            val undoStateDesc = stringResource(
                if (hudSummary.canUndo) R.string.capture_undo_state_enabled else R.string.capture_undo_state_disabled
            )
            val doneStateDesc = if (hudSummary.canFinish) {
                stringResource(
                    R.string.capture_done_state_ready,
                    hudSummary.capturedCount,
                    hudSummary.plannedCount
                )
            } else {
                stringResource(
                    R.string.capture_done_state_not_ready,
                    CaptureTuning.MIN_FRAMES_TO_FINISH
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = MAX_HUD_WIDTH)
                    .fillMaxWidth()
                    .padding(bottom = Dimens.Space8),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = colorScheme.surface.copy(alpha = HUD_PILL_ALPHA),
                    border = BorderStroke(1.dp, colorScheme.outline)
                ) {
                    IconButton(
                        onClick = onUndo,
                        enabled = hudSummary.canUndo,
                        modifier = Modifier
                            .size(Dimens.MinTouchTarget)
                            .semantics { stateDescription = undoStateDesc }
                            .testTag("capture_undo_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_undo),
                            contentDescription = stringResource(R.string.capture_undo_button),
                            tint = if (hudSummary.canUndo) {
                                colorScheme.onSurface
                            } else {
                                colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            }
                        )
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val shutterLabel = stringResource(R.string.capture_shutter_button)
                    FilledIconButton(
                        onClick = onManualShutter,
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = colorScheme.primary,
                            contentColor = colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .size(SHUTTER_BUTTON_SIZE)
                            .testTag("capture_shutter_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shutter),
                            contentDescription = shutterLabel,
                            modifier = Modifier.size(SHUTTER_ICON_SIZE)
                        )
                    }
                    Spacer(modifier = Modifier.height(Dimens.Space4))
                    Text(
                        text = shutterLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = colorScheme.onSurface
                    )
                }

                FilledTonalButton(
                    onClick = onDone,
                    enabled = hudSummary.canFinish,
                    shape = RoundedCornerShape(Dimens.RadiusLarge),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colorScheme.primaryContainer,
                        contentColor = colorScheme.onPrimaryContainer
                    ),
                    modifier = Modifier
                        .height(Dimens.MinTouchTarget)
                        .semantics { stateDescription = doneStateDesc }
                        .testTag("capture_done_button")
                ) {
                    Text(
                        text = stringResource(R.string.capture_done_button),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}

@Composable
private fun HintPill(
    hint: CaptureHint,
    reduceMotion: Boolean
) {
    if (reduceMotion) {
        HintPillContent(hint = hint)
    } else {
        AnimatedContent(
            targetState = hint,
            transitionSpec = {
                fadeIn(animationSpec = tween(HINT_ANIM_MS)) togetherWith
                    fadeOut(animationSpec = tween(HINT_ANIM_MS))
            },
            label = "hint_pill_transition"
        ) { targetHint ->
            HintPillContent(hint = targetHint)
        }
    }
}

@Composable
private fun HintPillContent(hint: CaptureHint) {
    val colorScheme = MaterialTheme.colorScheme
    val (bgColor, textColor) = when (hint) {
        CaptureHint.MOVE_SLOWER,
        CaptureHint.CAPTURE_FAILED,
        CaptureHint.STORAGE_LOW -> colorScheme.errorContainer to colorScheme.onErrorContainer

        CaptureHint.KEEP_UPRIGHT,
        CaptureHint.SENSOR_LOST -> colorScheme.secondaryContainer to colorScheme.onSecondaryContainer

        CaptureHint.HOLD_STILL,
        CaptureHint.HOLD_STILL_HDR,
        CaptureHint.SHOT_TAKEN,
        CaptureHint.ALL_DONE -> colorScheme.primaryContainer to colorScheme.onPrimaryContainer

        CaptureHint.MOVE_TO_TARGET -> colorScheme.surfaceVariant.copy(alpha = HUD_PILL_ALPHA) to colorScheme.onSurface
    }

    Surface(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        color = bgColor,
        modifier = Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
        }
    ) {
        Text(
            text = stringResource(hintStringRes(hint)),
            style = MaterialTheme.typography.labelLarge,
            color = textColor,
            modifier = Modifier
                .padding(horizontal = Dimens.Space12, vertical = Dimens.Space4)
                .testTag("capture_hint_pill")
        )
    }
}

@Composable
private fun CaptureWarningsBanner(
    warnings: List<CaptureWarningType>,
    batteryPercent: Int?,
    onDismiss: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        color = colorScheme.secondaryContainer.copy(alpha = 0.94f),
        contentColor = colorScheme.onSecondaryContainer,
        border = BorderStroke(1.dp, colorScheme.outline),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("capture_warnings_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Dimens.Space12, end = Dimens.Space4, top = Dimens.Space8, bottom = Dimens.Space8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = null,
                modifier = Modifier.size(Dimens.IconSize)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                warnings.forEach { warning ->
                    val text = when (warning) {
                        CaptureWarningType.LOW_BATTERY -> {
                            if (batteryPercent != null && batteryPercent >= 0) {
                                stringResource(R.string.capture_warning_low_battery, batteryPercent)
                            } else {
                                stringResource(R.string.capture_warning_low_battery_generic)
                            }
                        }
                        CaptureWarningType.THERMAL_HIGH -> stringResource(R.string.capture_warning_thermal_high)
                        CaptureWarningType.LOW_LIGHT -> stringResource(R.string.capture_warning_low_light)
                    }
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(Dimens.MinTouchTarget)
                    .testTag("capture_warning_dismiss_button")
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.capture_warning_dismiss_cd)
                )
            }
        }
    }
}

@StringRes
private fun hintStringRes(hint: CaptureHint): Int = when (hint) {
    CaptureHint.MOVE_TO_TARGET -> R.string.capture_hint_move_to_target
    CaptureHint.HOLD_STILL -> R.string.capture_hint_hold_still
    CaptureHint.HOLD_STILL_HDR -> R.string.capture_hint_hold_still_hdr
    CaptureHint.MOVE_SLOWER -> R.string.capture_hint_move_slower
    CaptureHint.KEEP_UPRIGHT -> R.string.capture_hint_keep_upright
    CaptureHint.SHOT_TAKEN -> R.string.capture_hint_shot_taken
    CaptureHint.ALL_DONE -> R.string.capture_hint_all_done
    CaptureHint.SENSOR_LOST -> R.string.capture_hint_sensor_lost
    CaptureHint.CAPTURE_FAILED -> R.string.capture_hint_capture_failed
    CaptureHint.STORAGE_LOW -> R.string.capture_hint_storage_low
}
