package app.spherecam.ui.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spherecam.BuildConfig
import app.spherecam.FeatureFlags
import app.spherecam.R
import app.spherecam.core.settings.JPEG_QUALITY_USE_PRESET_DEFAULT
import app.spherecam.core.settings.JpegQualityRule
import app.spherecam.ui.components.ConfirmDialog
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.components.SphereTopBar
import app.spherecam.ui.components.WindowWidthClass
import app.spherecam.ui.components.rememberWindowWidthClass
import app.spherecam.ui.permissions.PermissionRationaleDialog
import app.spherecam.ui.permissions.findActivity
import app.spherecam.ui.permissions.hasAnyPermission
import app.spherecam.ui.permissions.openAppSettings
import app.spherecam.ui.permissions.rememberMultiplePermissionsRequester
import app.spherecam.ui.permissions.shouldShowRationale
import app.spherecam.ui.theme.Dimens
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val LocationPermissions = arrayOf(
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.ACCESS_FINE_LOCATION
)

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onOpenLicenses: () -> Unit,
    onOpenCameraCheck: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val widthClass = rememberWindowWidthClass()

    var hasLocationPermission by remember {
        mutableStateOf(context.hasAnyPermission(*LocationPermissions))
    }
    var showLocationRationale by rememberSaveable { mutableStateOf(false) }
    var showDeleteRawConfirm by rememberSaveable { mutableStateOf(false) }

    val deniedMsg = stringResource(R.string.settings_location_denied_snackbar)
    val openSettingsLabel = stringResource(R.string.action_open_settings)
    val diagnosticsChooserTitle = stringResource(R.string.settings_share_diagnostics_chooser)
    val diagnosticsErrorMsg = stringResource(R.string.settings_share_diagnostics_error)
    val languageUnavailableMsg = stringResource(R.string.settings_language_unavailable)

    val locationRequester = rememberMultiplePermissionsRequester(LocationPermissions) { results ->
        val granted = results.values.any { it }
        hasLocationPermission = granted || context.hasAnyPermission(*LocationPermissions)
        if (hasLocationPermission) {
            viewModel.setLocationTagging(true)
        } else {
            viewModel.setLocationTagging(false)
            val showAction = activity?.shouldShowRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == false
            coroutineScope.launch {
                val action = snackbarHostState.showSnackbar(
                    message = deniedMsg,
                    actionLabel = if (showAction) openSettingsLabel else null,
                    duration = SnackbarDuration.Long
                )
                if (action == SnackbarResult.ActionPerformed) {
                    openAppSettings(context)
                }
            }
        }
    }

    LifecycleResumeEffect(context) {
        val grantedNow = context.hasAnyPermission(*LocationPermissions)
        hasLocationPermission = grantedNow
        if (!grantedNow && uiState.settings.locationTagging) {
            viewModel.setLocationTagging(false)
        }
        viewModel.refreshStorageUsage()
        onPauseOrDispose {}
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = { SphereTopBar(title = stringResource(R.string.nav_settings)) },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        if (uiState.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                LoadingState()
            }
        } else {
            val settings = uiState.settings
            val preset = settings.defaultPreset
            val effectiveQuality = JpegQualityRule.effectiveQuality(preset, settings.jpegQuality)
            var sliderQuality by remember(preset, effectiveQuality) {
                mutableFloatStateOf(effectiveQuality.toFloat())
            }

            val captureSection: @Composable () -> Unit = {
                SettingsSectionCard(title = stringResource(R.string.settings_section_capture)) {
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_awb_lock_title),
                        subtitle = stringResource(R.string.settings_awb_lock_subtitle),
                        checked = settings.awbLock,
                        onCheckedChange = viewModel::setAwbLock,
                        testTag = "switch_awb_lock"
                    )
                    SectionDivider()
                    val hdrSupported = FeatureFlags.PRO_HDR && uiState.hdrSupported
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_pro_hdr_title),
                        subtitle = when {
                            !FeatureFlags.PRO_HDR -> stringResource(R.string.settings_pro_hdr_later)
                            !uiState.hdrSupported -> stringResource(R.string.settings_pro_hdr_unsupported)
                            else -> stringResource(R.string.settings_pro_hdr_subtitle)
                        },
                        checked = settings.hdrEnabled && hdrSupported,
                        enabled = hdrSupported,
                        onCheckedChange = viewModel::setHdrEnabled,
                        testTag = "switch_pro_hdr"
                    )
                    SectionDivider()
                    GridDensityRow(
                        selected = settings.gridDensity,
                        onSelect = viewModel::setGridDensity
                    )
                    SectionDivider()
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_haptics_title),
                        subtitle = stringResource(R.string.settings_haptics_subtitle),
                        checked = settings.haptics,
                        onCheckedChange = viewModel::setHaptics,
                        testTag = "switch_haptics"
                    )
                    SectionDivider()
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_shutter_sound_title),
                        subtitle = stringResource(R.string.settings_shutter_sound_subtitle),
                        checked = settings.shutterSound,
                        onCheckedChange = viewModel::setShutterSound,
                        testTag = "switch_shutter_sound"
                    )
                }
            }

            val qualitySection: @Composable () -> Unit = {
                SettingsSectionCard(title = stringResource(R.string.settings_section_quality)) {
                    Text(
                        text = stringResource(R.string.settings_default_preset_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space8))
                    PresetCards(
                        selectedPreset = preset,
                        onSelectPreset = viewModel::setDefaultPreset
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space16))
                    SectionDivider()
                    Spacer(modifier = Modifier.height(Dimens.Space12))
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(Dimens.Space4)
                    ) {
                        Column {
                            Text(
                                text = stringResource(R.string.settings_jpeg_quality_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = if (settings.jpegQuality == JPEG_QUALITY_USE_PRESET_DEFAULT) {
                                    stringResource(
                                        R.string.settings_jpeg_quality_default_badge,
                                        sliderQuality.roundToInt()
                                    )
                                } else {
                                    stringResource(
                                        R.string.settings_jpeg_quality_custom_value,
                                        sliderQuality.roundToInt(),
                                        preset.minQuality,
                                        preset.maxQuality
                                    )
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = {
                                sliderQuality = preset.defaultQuality.toFloat()
                                viewModel.resetJpegQualityToPresetDefault()
                            },
                            enabled = settings.jpegQuality != JPEG_QUALITY_USE_PRESET_DEFAULT,
                            modifier = Modifier
                                .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                                .testTag("button_jpeg_preset_default")
                        ) {
                            Text(text = stringResource(R.string.settings_jpeg_preset_default))
                        }
                    }
                    Slider(
                        value = sliderQuality,
                        onValueChange = { sliderQuality = it },
                        onValueChangeFinished = {
                            viewModel.setJpegQuality(sliderQuality.roundToInt())
                        },
                        valueRange = preset.minQuality.toFloat()..preset.maxQuality.toFloat(),
                        steps = (preset.maxQuality - preset.minQuality - 1).coerceAtLeast(0),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("slider_jpeg_quality")
                    )
                    SectionDivider()
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_keep_raw_title),
                        subtitle = stringResource(R.string.settings_keep_raw_subtitle),
                        checked = settings.keepRawFrames,
                        onCheckedChange = viewModel::setKeepRawFrames,
                        testTag = "switch_keep_raw"
                    )
                }
            }

            val processingSection: @Composable () -> Unit = {
                SettingsSectionCard(title = stringResource(R.string.settings_section_processing)) {
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_stitch_charging_title),
                        subtitle = stringResource(R.string.settings_stitch_charging_subtitle),
                        checked = settings.stitchOnlyCharging,
                        onCheckedChange = viewModel::setStitchOnlyCharging,
                        testTag = "switch_stitch_charging"
                    )
                }
            }

            val locationSection: @Composable () -> Unit = {
                SettingsSectionCard(title = stringResource(R.string.settings_section_location)) {
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_location_title),
                        subtitle = stringResource(R.string.settings_location_subtitle),
                        checked = settings.locationTagging && hasLocationPermission,
                        onCheckedChange = { enable ->
                            if (!enable) {
                                viewModel.setLocationTagging(false)
                            } else if (context.hasAnyPermission(*LocationPermissions)) {
                                hasLocationPermission = true
                                viewModel.setLocationTagging(true)
                            } else if (activity?.shouldShowRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true) {
                                showLocationRationale = true
                            } else {
                                locationRequester.request()
                            }
                        },
                        testTag = "switch_location_tagging"
                    )
                }
            }

            val viewerSection: @Composable () -> Unit = {
                SettingsSectionCard(title = stringResource(R.string.settings_section_viewer)) {
                    SwitchSettingRow(
                        title = stringResource(R.string.settings_viewer_gyro_title),
                        subtitle = stringResource(R.string.settings_viewer_gyro_subtitle),
                        checked = settings.viewerGyroDefault,
                        onCheckedChange = viewModel::setViewerGyroDefault,
                        testTag = "switch_viewer_gyro"
                    )
                }
            }

            val storageSection: @Composable () -> Unit = {
                SettingsSectionCard(title = stringResource(R.string.settings_section_storage)) {
                    val totalFormatted = Formatter.formatShortFileSize(
                        context,
                        uiState.storageStats.totalSessionBytes
                    )
                    val rawFormatted = Formatter.formatShortFileSize(
                        context,
                        uiState.storageStats.stitchedRawBytes
                    )
                    Text(
                        text = if (uiState.isMeasuringStorage) {
                            stringResource(R.string.settings_storage_measuring)
                        } else {
                            stringResource(R.string.settings_storage_used_format, totalFormatted)
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space4))
                    Text(
                        text = if (uiState.storageStats.stitchedRawBytes > 0L) {
                            stringResource(R.string.settings_storage_raw_reclaimable, rawFormatted)
                        } else {
                            stringResource(R.string.settings_storage_raw_empty)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space12))
                    OutlinedButton(
                        onClick = { showDeleteRawConfirm = true },
                        enabled = !uiState.isDeletingRawFrames,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                            .testTag("button_delete_stitched_raw")
                    ) {
                        Text(text = stringResource(R.string.settings_storage_delete_raw))
                    }
                }
            }

            val aboutSection: @Composable () -> Unit = {
                SettingsSectionCard(title = stringResource(R.string.settings_section_about)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space4))
                    Text(
                        text = stringResource(
                            R.string.settings_about_version,
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Spacer(modifier = Modifier.height(Dimens.Space12))
                        SectionDivider()
                        SettingsActionRow(
                            title = stringResource(R.string.settings_language_title),
                            subtitle = stringResource(R.string.settings_language_subtitle),
                            onClick = {
                                val intent = Intent(Settings.ACTION_APP_LOCALE_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
                                val launched = runCatching {
                                    context.startActivity(intent)
                                    true
                                }.getOrDefault(false)
                                if (!launched) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(languageUnavailableMsg)
                                    }
                                }
                            },
                            testTag = "row_app_language"
                        )
                    } else {
                        Spacer(modifier = Modifier.height(Dimens.Space12))
                    }
                    SectionDivider()
                    SettingsActionRow(
                        title = stringResource(R.string.settings_share_diagnostics_title),
                        subtitle = stringResource(R.string.settings_share_diagnostics_subtitle),
                        onClick = {
                            viewModel.prepareDiagnosticsShare {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(diagnosticsErrorMsg)
                                }
                            }
                        },
                        enabled = !uiState.isLoadingDiagnosticsPreview && !uiState.isExportingDiagnostics,
                        testTag = "row_share_diagnostics"
                    )
                    SectionDivider()
                    SettingsActionRow(
                        title = stringResource(R.string.route_camera_check_title),
                        subtitle = null,
                        onClick = onOpenCameraCheck,
                        testTag = "row_camera_diagnostics"
                    )
                    SectionDivider()
                    SettingsActionRow(
                        title = stringResource(R.string.route_licenses_title),
                        subtitle = null,
                        onClick = onOpenLicenses,
                        testTag = "row_open_source_licenses"
                    )
                    SectionDivider()
                    Spacer(modifier = Modifier.height(Dimens.Space12))
                    Text(
                        text = stringResource(R.string.settings_about_privacy),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (widthClass == WindowWidthClass.EXPANDED) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentPadding = PaddingValues(
                        horizontal = Dimens.Space16,
                        vertical = Dimens.Space12
                    ),
                    verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
                ) {
                    item(key = "settings_two_pane") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Dimens.Space16),
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
                            ) {
                                captureSection()
                                processingSection()
                                locationSection()
                                viewerSection()
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
                            ) {
                                qualitySection()
                                storageSection()
                                aboutSection()
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentPadding = PaddingValues(
                        horizontal = Dimens.Space16,
                        vertical = Dimens.Space12
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
                ) {
                    item { captureSection() }
                    item { qualitySection() }
                    item { processingSection() }
                    item { locationSection() }
                    item { viewerSection() }
                    item { storageSection() }
                    item { aboutSection() }
                }
            }
        }
    }

    if (showLocationRationale) {
        PermissionRationaleDialog(
            title = stringResource(R.string.settings_location_rationale_title),
            body = stringResource(R.string.settings_location_rationale_body),
            confirmLabel = stringResource(R.string.action_allow),
            onConfirm = {
                showLocationRationale = false
                locationRequester.request()
            },
            onDismiss = {
                showLocationRationale = false
                viewModel.setLocationTagging(false)
            }
        )
    }

    if (showDeleteRawConfirm) {
        ConfirmDialog(
            title = stringResource(R.string.settings_storage_delete_confirm_title),
            body = stringResource(R.string.settings_storage_delete_confirm_body),
            confirmLabel = stringResource(R.string.action_delete),
            isDestructive = true,
            onConfirm = {
                showDeleteRawConfirm = false
                viewModel.deleteRawFramesOfStitchedSpheres { freed ->
                    val message = if (freed > 0L) {
                        context.getString(
                            R.string.settings_storage_freed_snackbar,
                            Formatter.formatShortFileSize(context, freed)
                        )
                    } else {
                        context.getString(R.string.settings_storage_nothing_freed_snackbar)
                    }
                    coroutineScope.launch { snackbarHostState.showSnackbar(message) }
                }
            },
            onDismiss = { showDeleteRawConfirm = false }
        )
    }

    val diagPreview = uiState.diagnosticsPreview
    if (diagPreview != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDiagnosticsDialog,
            title = { Text(text = stringResource(R.string.settings_share_diagnostics_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                    Text(
                        text = stringResource(R.string.settings_share_diagnostics_confirm_intro),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = stringResource(
                            R.string.settings_share_diagnostics_item_logs,
                            diagPreview.logFileNames.size
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = stringResource(
                            R.string.settings_share_diagnostics_item_reports,
                            diagPreview.reportSessionIds.size
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = stringResource(
                            R.string.settings_share_diagnostics_item_sessions,
                            diagPreview.sessionJsonIds.size
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = stringResource(R.string.settings_share_diagnostics_item_device),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.exportAndShareDiagnostics(
                            chooserTitle = diagnosticsChooserTitle,
                            onReady = { intent ->
                                runCatching { context.startActivity(intent) }.onFailure {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(diagnosticsErrorMsg)
                                    }
                                }
                            },
                            onError = {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(diagnosticsErrorMsg)
                                }
                            }
                        )
                    },
                    modifier = Modifier.testTag("button_confirm_share_diagnostics")
                ) {
                    Text(text = stringResource(R.string.settings_share_diagnostics_confirm_button))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissDiagnosticsDialog) {
                    Text(text = stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun SettingsActionRow(
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    testTag: String,
    enabled: Boolean = true
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = Dimens.Space12),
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
                    style = MaterialTheme.typography.titleMedium
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(Dimens.Space4))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = title,
                modifier = Modifier.size(Dimens.IconSize)
            )
        }
    }
}

