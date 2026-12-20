package app.spherecam.ui.viewer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.core.viewer.ProjectionMode
import app.spherecam.sensors.SensorKind
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme

private const val OVERLAY_SCRIM_ALPHA = 0.62f
private const val PILL_SCRIM_ALPHA = 0.72f
private val OverlayButtonBg = Color.Black.copy(alpha = OVERLAY_SCRIM_ALPHA)
private val BottomPillBg = Color.Black.copy(alpha = PILL_SCRIM_ALPHA)

@Composable
fun ViewerTopOverlay(
    visible: Boolean,
    showActions: Boolean,
    canOpenFullRes: Boolean,
    showSaveToPhotos: Boolean,
    canRestitch: Boolean,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    onInfo: () -> Unit,
    onShare: () -> Unit,
    onOpenFullResolution: () -> Unit,
    onSaveToPhotos: () -> Unit,
    onRestitch: () -> Unit,
    reduceMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = if (reduceMotion) fadeIn(tween(0)) else fadeIn(),
        exit = if (reduceMotion) fadeOut(tween(0)) else fadeOut(),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = Dimens.Space12, vertical = Dimens.Space8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space12),
                modifier = Modifier.weight(1f)
            ) {
                OverlayCircleIconButton(
                    iconRes = R.drawable.ic_arrow_back,
                    contentDescription = stringResource(R.string.action_back),
                    onClick = onBack,
                    modifier = Modifier.testTag("viewer_back_button")
                )
                Surface(
                    color = OverlayButtonBg,
                    contentColor = Color.White,
                    shape = RoundedCornerShape(Dimens.RadiusLarge)
                ) {
                    Text(
                        text = stringResource(R.string.route_viewer_title),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = Dimens.Space16, vertical = Dimens.Space8)
                    )
                }
            }

            if (showActions) {
                Row(horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                    OverlayCircleIconButton(
                        iconRes = R.drawable.ic_info,
                        contentDescription = stringResource(R.string.viewer_info),
                        onClick = onInfo,
                        modifier = Modifier.testTag("viewer_info_button")
                    )
                    OverlayCircleIconButton(
                        iconRes = R.drawable.ic_share,
                        contentDescription = stringResource(R.string.viewer_share),
                        onClick = onShare,
                        modifier = Modifier.testTag("viewer_share_button")
                    )
                    if (canOpenFullRes || showSaveToPhotos || canRestitch) {
                        Box {
                            OverlayCircleIconButton(
                                iconRes = R.drawable.ic_more_vert,
                                contentDescription = stringResource(R.string.viewer_more_actions),
                                onClick = { onMenuExpandedChange(true) },
                                modifier = Modifier.testTag("viewer_more_button")
                            )
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { onMenuExpandedChange(false) }
                            ) {
                                if (canOpenFullRes) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.viewer_action_full_res)) },
                                        onClick = {
                                            onMenuExpandedChange(false)
                                            onOpenFullResolution()
                                        },
                                        modifier = Modifier.testTag("viewer_menu_full_res")
                                    )
                                }
                                if (showSaveToPhotos) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.viewer_action_save_to_photos)) },
                                        onClick = {
                                            onMenuExpandedChange(false)
                                            onSaveToPhotos()
                                        },
                                        modifier = Modifier.testTag("viewer_menu_save_to_photos")
                                    )
                                }
                                if (canRestitch) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.viewer_action_restitch)) },
                                        onClick = {
                                            onMenuExpandedChange(false)
                                            onRestitch()
                                        },
                                        modifier = Modifier.testTag("viewer_menu_restitch")
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ViewerBottomOverlay(
    visible: Boolean,
    projection: ProjectionMode,
    isGyroEnabled: Boolean,
    sensorKind: SensorKind,
    onSelectProjection: (ProjectionMode) -> Unit,
    onToggleGyro: () -> Unit,
    onRecenter: () -> Unit,
    onReset: () -> Unit,
    reduceMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = if (reduceMotion) fadeIn(tween(0)) else fadeIn(),
        exit = if (reduceMotion) fadeOut(tween(0)) else fadeOut(),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = Dimens.Space16, vertical = Dimens.Space12),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            if (sensorKind == SensorKind.NONE) {
                Surface(
                    color = OverlayButtonBg,
                    contentColor = Color.White,
                    shape = RoundedCornerShape(Dimens.RadiusSmall)
                ) {
                    Text(
                        text = stringResource(R.string.viewer_gyro_unavailable),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = Dimens.Space12, vertical = Dimens.Space4)
                    )
                }
            }

            Surface(
                color = BottomPillBg,
                contentColor = Color.White,
                shape = RoundedCornerShape(Dimens.RadiusLarge)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = Dimens.Space12, vertical = Dimens.Space8),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Dimens.Space4)
                ) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ProjectionChip(
                            label = stringResource(R.string.viewer_proj_normal),
                            selected = projection == ProjectionMode.NORMAL,
                            onClick = { onSelectProjection(ProjectionMode.NORMAL) },
                            modifier = Modifier.testTag("viewer_proj_normal")
                        )
                        ProjectionChip(
                            label = stringResource(R.string.viewer_proj_planet),
                            selected = projection == ProjectionMode.LITTLE_PLANET,
                            onClick = { onSelectProjection(ProjectionMode.LITTLE_PLANET) },
                            modifier = Modifier.testTag("viewer_proj_planet")
                        )
                        ProjectionChip(
                            label = stringResource(R.string.viewer_proj_fisheye),
                            selected = projection == ProjectionMode.FISHEYE,
                            onClick = { onSelectProjection(ProjectionMode.FISHEYE) },
                            modifier = Modifier.testTag("viewer_proj_fisheye")
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Dimens.Space12),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val gyroAvailable = sensorKind != SensorKind.NONE
                        val gyroStateText = when {
                            !gyroAvailable -> stringResource(R.string.viewer_gyro_unavailable)
                            isGyroEnabled -> stringResource(R.string.viewer_gyro_on)
                            else -> stringResource(R.string.viewer_gyro_off)
                        }
                        val gyroContentColor = when {
                            !gyroAvailable -> Color.White.copy(alpha = 0.38f)
                            isGyroEnabled -> MaterialTheme.colorScheme.primary
                            else -> Color.White
                        }
                        IconButton(
                            onClick = onToggleGyro,
                            enabled = gyroAvailable,
                            modifier = Modifier
                                .defaultMinSize(
                                    minWidth = Dimens.MinTouchTarget,
                                    minHeight = Dimens.MinTouchTarget
                                )
                                .semantics { stateDescription = gyroStateText }
                                .testTag("viewer_gyro_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_gyro),
                                contentDescription = stringResource(R.string.viewer_gyro_toggle),
                                tint = gyroContentColor
                            )
                        }

                        AnimatedVisibility(
                            visible = isGyroEnabled && gyroAvailable,
                            enter = if (reduceMotion) fadeIn(tween(0)) else fadeIn(),
                            exit = if (reduceMotion) fadeOut(tween(0)) else fadeOut()
                        ) {
                            IconButton(
                                onClick = onRecenter,
                                modifier = Modifier
                                    .defaultMinSize(
                                        minWidth = Dimens.MinTouchTarget,
                                        minHeight = Dimens.MinTouchTarget
                                    )
                                    .testTag("viewer_recenter_button")
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_recenter),
                                    contentDescription = stringResource(R.string.viewer_recenter),
                                    tint = Color.White
                                )
                            }
                        }

                        IconButton(
                            onClick = onReset,
                            modifier = Modifier
                                .defaultMinSize(
                                    minWidth = Dimens.MinTouchTarget,
                                    minHeight = Dimens.MinTouchTarget
                                )
                                .testTag("viewer_reset_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_reset),
                                contentDescription = stringResource(R.string.viewer_reset_view),
                                tint = Color.White
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayCircleIconButton(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = OverlayButtonBg,
        contentColor = Color.White,
        shape = CircleShape,
        modifier = modifier
    ) {
        IconButton(
            onClick = onClick,
            modifier = Modifier.size(Dimens.MinTouchTarget)
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = contentDescription
            )
        }
    }
}

@Composable
private fun ProjectionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent,
            labelColor = Color.White.copy(alpha = 0.82f),
            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
            selectedLabelColor = MaterialTheme.colorScheme.primary
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = Color.White.copy(alpha = 0.24f),
            selectedBorderColor = MaterialTheme.colorScheme.primary
        ),
        modifier = modifier.defaultMinSize(minHeight = Dimens.MinTouchTarget)
    )
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D10)
@Composable
private fun ViewerControlsDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Box(modifier = Modifier.padding(16.dp)) {
            ViewerBottomOverlay(
                visible = true,
                projection = ProjectionMode.LITTLE_PLANET,
                isGyroEnabled = true,
                sensorKind = SensorKind.GAME,
                onSelectProjection = {},
                onToggleGyro = {},
                onRecenter = {},
                onReset = {}
            )
        }
    }
}
