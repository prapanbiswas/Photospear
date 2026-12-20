package app.spherecam.ui.capture

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.spherecam.AppContainer
import app.spherecam.FeatureFlags
import app.spherecam.R
import app.spherecam.container
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.ui.components.isNaturalLandscapeTablet
import app.spherecam.ui.stitch.PresetSheet
import app.spherecam.ui.theme.Dimens
import kotlinx.coroutines.launch

// Default portrait FOV fallback prior to planner initialization (consistent with step 7 51.9 x 66.0).
private const val DEFAULT_PORTRAIT_HFOV_DEG = 51.9
private const val DEFAULT_PORTRAIT_VFOV_DEG = 66.0
private val SNACKBAR_TOP_CLEARANCE = 88.dp

@Composable
fun CaptureRoute(
    onBack: () -> Unit,
    onOpenGallery: () -> Unit,
    onCaptureAgain: () -> Unit
) {
    val container = LocalContext.current.container

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        BackHandler(onBack = onBack)
        CameraPermissionGate(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
        ) {
            CaptureRouteContent(
                container = container,
                onBack = onBack,
                onOpenGallery = onOpenGallery,
                onCaptureAgain = onCaptureAgain
            )
        }
    }
}

@Composable
private fun CaptureRouteContent(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenGallery: () -> Unit,
    onCaptureAgain: () -> Unit
) {
    val captureViewModel: CaptureViewModel = viewModel(
        factory = CaptureViewModel.factory(container)
    )
    LaunchedEffect(captureViewModel) {
        captureViewModel.onPermissionGrantedResume()
    }
    CaptureScreen(
        viewModel = captureViewModel,
        onBack = onBack,
        onOpenGallery = onOpenGallery,
        onCaptureAgain = onCaptureAgain
    )
}

@Composable
fun CaptureScreen(
    viewModel: CaptureViewModel,
    onBack: () -> Unit,
    onOpenGallery: () -> Unit,
    onCaptureAgain: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val previewSize by viewModel.previewSize.collectAsStateWithLifecycle()
    val hotFrameState = viewModel.hotFrame.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var flashTriggerCount by remember { mutableIntStateOf(0) }
    var showStitchPresetSheet by remember { mutableStateOf(false) }
    var pendingPresetSelection by remember { mutableStateOf<Pair<QualityPreset, Int>?>(null) }
    val reduceMotion = rememberReduceMotion()
    val settingsUnavailableMsg = stringResource(R.string.capture_storage_settings_unavailable)

    fun openStorageSettings() {
        val opened = launchInternalStorageSettings(context)
        if (!opened) {
            scope.launch {
                snackbarHostState.showSnackbar(settingsUnavailableMsg)
            }
        }
    }

    PortraitLockEffect()
    KeepScreenOnEffect()
    CaptureLifecycleEffect(
        onLifecycleStop = viewModel::onLifecycleStop,
        onLifecycleStart = viewModel::onLifecycleStart
    )
    CaptureFeedbackEffect(
        uiEvents = viewModel.uiEvents,
        snackbarHostState = snackbarHostState,
        onShotSavedFlash = { flashTriggerCount++ },
        onNavigateBack = onBack,
        onOpenGallery = onOpenGallery,
        onCaptureAgain = onCaptureAgain
    )

    BackHandler {
        when {
            state.showCoachOverlay -> viewModel.onDismissCaptureCoach()
            state.showLeaveDialog -> viewModel.onContinueCapture()
            else -> viewModel.onLeaveRequested()
        }
    }

    val portraitHFov = state.plan?.portraitHFovDeg ?: DEFAULT_PORTRAIT_HFOV_DEG
    val portraitVFov = state.plan?.portraitVFovDeg ?: DEFAULT_PORTRAIT_VFOV_DEG
    val showLiveLayers = state.stage == CaptureStage.READY ||
        state.stage == CaptureStage.ACTIVE ||
        state.stage == CaptureStage.FINISH_REVIEW ||
        state.stage == CaptureStage.SAVING

    val config = LocalConfiguration.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val isNaturalTablet = remember(context, maxWidth, maxHeight, config.smallestScreenWidthDp) {
            isNaturalLandscapeTablet(
                context = context,
                windowWidthDp = maxWidth.value.toInt(),
                windowHeightDp = maxHeight.value.toInt(),
                smallestScreenWidthDp = config.smallestScreenWidthDp
            )
        }
        val isPortraitBlocked = isNaturalTablet || maxWidth > maxHeight
        LaunchedEffect(isPortraitBlocked) {
            viewModel.onPortraitViolationChanged(isPortraitBlocked)
        }

        if (showLiveLayers) {
            // Layer 1 (bottom): Hardware Camera2 TextureView preview.
            val currentPreviewSize = previewSize
            if (currentPreviewSize != null) {
                CameraPreview(
                    onSurfaceChanged = viewModel::setPreviewSurface,
                    previewSize = currentPreviewSize,
                    sensorOrientation = state.sensorOrientation,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                )
            }

            // Layer 2: 60 Hz guided reticle, dots, footprints, level line, edge guidance, flash.
            CaptureOverlay(
                hotFrameState = hotFrameState,
                plan = state.plan,
                startHeadingDeg = state.startHeadingDeg,
                portraitHFovDeg = portraitHFov,
                portraitVFovDeg = portraitVFov,
                flashTriggerCount = flashTriggerCount,
                reduceMotion = reduceMotion,
                modifier = Modifier.fillMaxSize()
            )

            // Layer 3: HUD (close, counter pill, hint pill, warnings, mini-map, shutter controls).
            if (state.stage != CaptureStage.SAVING) {
                CaptureHud(
                    hotFrameState = hotFrameState,
                    plan = state.plan,
                    startHeadingDeg = state.startHeadingDeg,
                    holes = if (state.stage == CaptureStage.FINISH_REVIEW) {
                        state.finishReport?.holes.orEmpty()
                    } else {
                        emptyList()
                    },
                    showBottomControls = state.stage == CaptureStage.ACTIVE,
                    reduceMotion = reduceMotion,
                    hdrEnabled = state.hdrEnabled,
                    activeWarnings = state.activeWarnings,
                    batteryPercent = state.batteryPercent,
                    onDismissWarnings = viewModel::onDismissWarnings,
                    onClose = viewModel::onLeaveRequested,
                    onUndo = viewModel::onUndo,
                    onManualShutter = viewModel::onManualShutter,
                    onDone = viewModel::onDone,
                    modifier = Modifier.safeDrawingPadding()
                )
            }
        }

        // Layer 5: Stage-specific cards, dialogs, and overlays.
        when (state.stage) {
            CaptureStage.PREPARING -> {
                CaptureProgressOverlay(labelRes = R.string.capture_preparing_label)
            }

            CaptureStage.STORAGE_BLOCKED -> {
                val check = state.storageCheck
                if (check != null) {
                    StorageBlockedPanel(
                        freeBytes = check.freeBytes,
                        requiredBytes = check.requiredBytes,
                        onOpenStorageSettings = ::openStorageSettings,
                        onCheckAgain = viewModel::onCheckStorageAgain,
                        onBack = viewModel::onLeaveRequested,
                        modifier = Modifier.safeDrawingPadding()
                    )
                }
            }

            CaptureStage.READY -> {
                ReadyPanel(
                    canStart = state.canStart,
                    isResuming = state.isResuming,
                    resumedCapturedCount = state.resumedCapturedCount,
                    resumedPlannedCount = state.resumedPlannedCount,
                    onStart = viewModel::onStart,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .safeDrawingPadding()
                        .padding(Dimens.Space16)
                )
            }

            CaptureStage.ACTIVE -> Unit

            CaptureStage.FINISH_REVIEW -> {
                val report = state.finishReport
                if (report != null) {
                    ReviewSheet(
                        report = report,
                        onCaptureMissing = viewModel::onCaptureMissing,
                        onFinishAnyway = viewModel::onFinishAnyway,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .safeDrawingPadding()
                            .padding(Dimens.Space16)
                    )
                }
            }

            CaptureStage.SAVING -> {
                CaptureProgressOverlay(labelRes = R.string.capture_saving_label)
            }

            CaptureStage.SAVED -> {
                val savedSessionId = state.lastSavedSessionId
                val stitchTrigger = app.spherecam.ui.permissions.rememberStitchTrigger {
                    val chosen = pendingPresetSelection
                    pendingPresetSelection = null
                    viewModel.onStitchNow(
                        preset = chosen?.first,
                        jpegQuality = chosen?.second
                    )
                }
                SavedPanel(
                    frameCount = state.savedFrameCount,
                    onOpenGallery = viewModel::onOpenGallery,
                    onCaptureAgain = viewModel::onCaptureAgain,
                    onStitchNow = if (FeatureFlags.STITCHING && savedSessionId != null) {
                        { showStitchPresetSheet = true }
                    } else {
                        null
                    },
                    modifier = Modifier.safeDrawingPadding()
                )
                if (showStitchPresetSheet && savedSessionId != null) {
                    PresetSheet(
                        isRestitch = false,
                        hasExistingMediaUri = false,
                        initialPreset = state.defaultPreset,
                        initialJpegQualitySetting = state.defaultJpegQualitySetting,
                        onConfirm = { preset, quality, _ ->
                            showStitchPresetSheet = false
                            pendingPresetSelection = preset to quality
                            stitchTrigger(savedSessionId)
                        },
                        onDismiss = { showStitchPresetSheet = false }
                    )
                }
            }

            CaptureStage.ERROR -> {
                CaptureErrorPanel(
                    errorResId = state.errorResId ?: R.string.capture_error_session_failed,
                    errorArg = state.errorArg,
                    onRetry = viewModel::retry,
                    onBack = onBack,
                    modifier = Modifier.safeDrawingPadding()
                )
            }
        }

        if (state.paused && state.stage == CaptureStage.ACTIVE && !state.portraitBlocked) {
            if (state.lowStoragePaused) {
                LowStoragePausedOverlay(
                    capturedCount = hotFrameState.value.capture?.ui?.capturedCount ?: 0,
                    onFinish = viewModel::onFinishAnyway,
                    onOpenStorageSettings = ::openStorageSettings,
                    onResume = viewModel::onResumeCapture
                )
            } else {
                PausedOverlay(onResume = viewModel::onResumeCapture)
            }
        }

        if (state.showCoachOverlay &&
            state.stage == CaptureStage.READY &&
            !state.portraitBlocked
        ) {
            CaptureCoachOverlay(onDismiss = viewModel::onDismissCaptureCoach)
        }

        if (state.portraitBlocked &&
            state.stage != CaptureStage.SAVED &&
            state.stage != CaptureStage.ERROR &&
            state.stage != CaptureStage.STORAGE_BLOCKED
        ) {
            PortraitGuardOverlay(isTabletGuard = isNaturalTablet)
        }

        if (state.showLeaveDialog) {
            LeaveDialog(
                capturedCount = hotFrameState.value.capture?.ui?.capturedCount ?: 0,
                onContinue = viewModel::onContinueCapture,
                onDiscard = viewModel::onDiscardCapture,
                onFinish = viewModel::onFinishAnyway
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .safeDrawingPadding()
                .padding(top = SNACKBAR_TOP_CLEARANCE, start = Dimens.Space16, end = Dimens.Space16)
        )
    }
}

private fun launchInternalStorageSettings(context: Context): Boolean = runCatching {
    val intent = Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    if (intent.resolveActivity(context.packageManager) != null) {
        context.startActivity(intent)
        true
    } else {
        false
    }
}.getOrDefault(false)
