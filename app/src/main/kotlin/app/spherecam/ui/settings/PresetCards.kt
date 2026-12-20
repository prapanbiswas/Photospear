package app.spherecam.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.core.settings.GridDensity
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.ui.components.MAX_ADAPTIVE_CONTENT_WIDTH
import app.spherecam.ui.components.SectionHeader
import app.spherecam.ui.theme.Dimens

private val MaxSettingsWidth = MAX_ADAPTIVE_CONTENT_WIDTH
private const val DISABLED_ROW_ALPHA = 0.52f

@Composable
fun PresetCards(
    selectedPreset: QualityPreset,
    onSelectPreset: (QualityPreset) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
    ) {
        QualityPreset.entries.forEach { preset ->
            val isSelected = preset == selectedPreset
            PresetOptionCard(
                preset = preset,
                selected = isSelected,
                onClick = { onSelectPreset(preset) }
            )
        }
    }
}

@Composable
private fun PresetOptionCard(
    preset: QualityPreset,
    selected: Boolean,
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
            .semantics {
                this.selected = selected
            }
            .testTag("preset_card_${preset.name.lowercase()}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.Space16, vertical = Dimens.Space12),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                    verticalArrangement = Arrangement.spacedBy(Dimens.Space4)
                ) {
                    Text(
                        text = stringResource(presetTitleRes(preset)),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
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
                    text = stringResource(presetNoteRes(preset)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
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

@Composable
internal fun SettingsSectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = MaxSettingsWidth)
    ) {
        SectionHeader(
            title = title,
            modifier = Modifier.padding(bottom = Dimens.Space8)
        )
        Surface(
            shape = RoundedCornerShape(Dimens.RadiusLarge),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(Dimens.Space16),
                content = content
            )
        }
    }
}

@Composable
internal fun SwitchSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
            .padding(vertical = Dimens.Space4)
            .alpha(if (enabled) 1f else DISABLED_ROW_ALPHA),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = Dimens.Space12)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(Dimens.Space4))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
internal fun GridDensityRow(
    selected: GridDensity,
    onSelect: (GridDensity) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Dimens.Space8)
    ) {
        Text(
            text = stringResource(R.string.settings_grid_density_title),
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(modifier = Modifier.height(Dimens.Space4))
        Text(
            text = stringResource(R.string.settings_grid_density_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(Dimens.Space8))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            FilterChip(
                selected = selected == GridDensity.NORMAL,
                onClick = { onSelect(GridDensity.NORMAL) },
                label = { Text(stringResource(R.string.settings_grid_normal)) },
                modifier = Modifier
                    .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                    .testTag("chip_grid_normal")
            )
            FilterChip(
                selected = selected == GridDensity.DENSE,
                onClick = { onSelect(GridDensity.DENSE) },
                label = { Text(stringResource(R.string.settings_grid_dense)) },
                modifier = Modifier
                    .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                    .testTag("chip_grid_dense")
            )
        }
    }
}

@Composable
internal fun SectionDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = Dimens.Space8),
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
    )
}

private fun presetTitleRes(preset: QualityPreset): Int = when (preset) {
    QualityPreset.STANDARD -> R.string.preset_standard_title
    QualityPreset.BALANCED -> R.string.preset_balanced_title
    QualityPreset.HIGH -> R.string.preset_high_title
    QualityPreset.STUDIO -> R.string.preset_studio_title
}

private fun presetNoteRes(preset: QualityPreset): Int = when (preset) {
    QualityPreset.STANDARD -> R.string.preset_standard_note
    QualityPreset.BALANCED -> R.string.preset_balanced_note
    QualityPreset.HIGH -> R.string.preset_high_note
    QualityPreset.STUDIO -> R.string.preset_studio_note
}
