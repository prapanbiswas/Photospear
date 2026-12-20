package app.spherecam.ui.stitch

import android.app.ActivityManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.core.settings.JPEG_QUALITY_USE_PRESET_DEFAULT
import app.spherecam.core.settings.JpegQualityRule
import app.spherecam.core.stitch.MemoryProfile
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.ui.theme.Dimens
import kotlin.math.roundToInt

// Studio 12K requires the 900 MB memory profile (CONTRACT `presets`).
private const val STUDIO_MIN_MEMORY_PROFILE_MB = 900

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PresetSheet(
    isRestitch: Boolean,
    hasExistingMediaUri: Boolean,
    initialPreset: QualityPreset = QualityPreset.HIGH,
    initialJpegQualitySetting: Int = JPEG_QUALITY_USE_PRESET_DEFAULT,
    onConfirm: (preset: QualityPreset, jpegQuality: Int, keepBoth: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val memoryBudgetMb = remember(context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am != null) {
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            MemoryProfile.budgetMb(info.availMem)
        } else {
            STUDIO_MIN_MEMORY_PROFILE_MB
        }
    }

    var selectedPreset by remember(initialPreset) { mutableStateOf(initialPreset) }
    var selectedQuality by remember(initialPreset, initialJpegQualitySetting) {
        mutableIntStateOf(JpegQualityRule.effectiveQuality(initialPreset, initialJpegQualitySetting))
    }
    var keepBoth by remember(isRestitch, hasExistingMediaUri) { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Dimens.Space24, vertical = Dimens.Space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
        ) {
            Text(
                text = stringResource(
                    if (isRestitch) R.string.preset_sheet_title_restitch else R.string.preset_sheet_title_stitch
                ),
                style = MaterialTheme.typography.titleLarge
            )

            QualityPreset.entries.forEach { preset ->
                val selected = preset == selectedPreset
                val studioLowRam = preset == QualityPreset.STUDIO && memoryBudgetMb < STUDIO_MIN_MEMORY_PROFILE_MB
                PresetSheetCard(
                    preset = preset,
                    selected = selected,
                    memoryBudgetMb = memoryBudgetMb,
                    studioLowRamWarning = studioLowRam,
                    onClick = {
                        selectedPreset = preset
                        selectedQuality = JpegQualityRule.effectiveQuality(preset, initialJpegQualitySetting)
                    }
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(Dimens.Space4)) {
                Text(
                    text = stringResource(R.string.preset_sheet_quality_label, selectedQuality),
                    style = MaterialTheme.typography.titleSmall
                )
                Slider(
                    value = selectedQuality.toFloat(),
                    onValueChange = { value ->
                        selectedQuality = value.roundToInt().coerceIn(
                            selectedPreset.minQuality,
                            selectedPreset.maxQuality
                        )
                    },
                    valueRange = selectedPreset.minQuality.toFloat()..selectedPreset.maxQuality.toFloat(),
                    steps = (selectedPreset.maxQuality - selectedPreset.minQuality - 1).coerceAtLeast(0),
                    modifier = Modifier.testTag("preset_sheet_quality_slider")
                )
            }

            if (isRestitch && hasExistingMediaUri) {
                Column(verticalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                    Text(
                        text = stringResource(R.string.preset_sheet_export_mode_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                        FilterChip(
                            selected = !keepBoth,
                            onClick = { keepBoth = false },
                            label = { Text(stringResource(R.string.preset_sheet_export_replace)) },
                            modifier = Modifier
                                .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                                .testTag("preset_sheet_replace_chip")
                        )
                        FilterChip(
                            selected = keepBoth,
                            onClick = { keepBoth = true },
                            label = { Text(stringResource(R.string.preset_sheet_export_keep_both)) },
                            modifier = Modifier
                                .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                                .testTag("preset_sheet_keep_both_chip")
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space12)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag("preset_sheet_cancel_button")
                ) {
                    Text(text = stringResource(R.string.action_cancel))
                }
                Button(
                    onClick = { onConfirm(selectedPreset, selectedQuality, keepBoth) },
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag("preset_sheet_confirm_button")
                ) {
                    Text(
                        text = stringResource(
                            if (isRestitch) {
                                R.string.preset_sheet_confirm_restitch
                            } else {
                                R.string.preset_sheet_confirm_stitch
                            }
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetSheetCard(
    preset: QualityPreset,
    selected: Boolean,
    memoryBudgetMb: Int,
    studioLowRamWarning: Boolean,
    onClick: () -> Unit
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surface
    }
    val borderStroke = if (selected) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        color = containerColor,
        border = borderStroke,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
            .semantics { this.selected = selected }
            .testTag("preset_sheet_card_${preset.name.lowercase()}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.Space16, vertical = Dimens.Space12),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(sheetPresetTitleRes(preset)),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = stringResource(
                            R.string.settings_preset_dimensions,
                            preset.outputWidth,
                            preset.outputHeight
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(modifier = Modifier.height(Dimens.Space4))
                Text(
                    text = stringResource(sheetPresetTimeRes(preset)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(Dimens.Space4))
                Text(
                    text = if (studioLowRamWarning) {
                        stringResource(R.string.preset_sheet_studio_ram_warning, memoryBudgetMb)
                    } else {
                        stringResource(
                            R.string.preset_sheet_ram_ok,
                            memoryBudgetMb,
                            preset.minRecommendedRamGb
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (studioLowRamWarning) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            if (selected) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = stringResource(R.string.settings_preset_selected),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(Dimens.IconSize)
                )
            }
        }
    }
}

private fun sheetPresetTitleRes(preset: QualityPreset): Int = when (preset) {
    QualityPreset.STANDARD -> R.string.preset_standard_title
    QualityPreset.BALANCED -> R.string.preset_balanced_title
    QualityPreset.HIGH -> R.string.preset_high_title
    QualityPreset.STUDIO -> R.string.preset_studio_title
}

private fun sheetPresetTimeRes(preset: QualityPreset): Int = when (preset) {
    QualityPreset.STANDARD -> R.string.preset_sheet_time_fast
    QualityPreset.BALANCED -> R.string.preset_sheet_time_balanced
    QualityPreset.HIGH -> R.string.preset_sheet_time_high
    QualityPreset.STUDIO -> R.string.preset_sheet_time_studio
}
