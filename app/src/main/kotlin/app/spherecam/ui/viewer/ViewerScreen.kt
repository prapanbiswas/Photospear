package app.spherecam.ui.viewer

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.spherecam.BuildConfig
import app.spherecam.R
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.core.viewer.ProjectionMode
import app.spherecam.sensors.SensorKind
import app.spherecam.ui.capture.rememberReduceMotion
import app.spherecam.ui.components.ErrorState
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.permissions.rememberStitchTrigger
import app.spherecam.ui.stitch.PresetSheet
import app.spherecam.ui.theme.Dimens
import app.spherecam.viewer.ViewerController
import app.spherecam.viewer.gl.PanoGlView
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Auto-hide controls overlay after 3 seconds of inactivity per Prompt 04 requirement.
private const val CONTROLS_AUTO_HIDE_MS = 3_000L
private const val HINT_AUTO_DISMISS_MS = 4_500L
private const val HUD_SCRIM_ALPHA = 0.64f
private val HudPillBg = Color.Black.copy(alpha = HUD_SCRIM_ALPHA)

@Composable
fun ViewerScreen(
    viewModel: ViewerViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }
    val chooserTitle = stringResource(R.string.viewer_share_chooser)
    val reduceMotion = rememberReduceMotion()

    var glViewRef by remember { mutableStateOf<PanoGlView?>(null) }
    var controlsVisible by remember { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var topMenuExpanded by remember { mutableStateOf(false) }
    var showRestitchSheet by remember { mutableStateOf(false) }
    var appliedDefaultGyro by remember { mutableStateOf(false) }
    var pendingRestitchParams by remember {
        mutableStateOf<Triple<QualityPreset, Int, Boolean>?>(null)
    }

    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("image/jpeg")
    ) { uri ->
        if (uri != null) {
            viewModel.saveToDocumentUri(uri)
        }
    }

    val stitchTrigger = rememberStitchTrigger {
        val params = pendingRestitchParams
        pendingRestitchParams = null
        if (params != null) {
            viewModel.restitch(
                preset = params.first,
                jpegQuality = params.second,
                keepBoth = params.third
            )
        }
    }

    val controller = remember(context) {
        ViewerController(
            context = context,
            onSingleTap = {
                controlsVisible = !controlsVisible
                interactionTick++
            },
            onUserInteraction = {
                interactionTick++
                viewModel.dismissFirstRunHint()
            },
            onRequestRender = { snapshot ->
                glViewRef?.updateRenderSnapshot(snapshot)
            }
        )
    }

    val viewState by controller.viewState.collectAsStateWithLifecycle()
    val isGyroEnabled by controller.isGyroEnabled.collectAsStateWithLifecycle()
    val renderSnapshot by controller.renderSnapshot.collectAsStateWithLifecycle()

    LaunchedEffect(uiState.cropResolution) {
        uiState.cropResolution?.let { crop ->
            controller.applyCropResolution(crop)
        }
    }

    LaunchedEffect(uiState.initialGyroDefault) {
        if (!appliedDefaultGyro && uiState.initialGyroDefault) {
            appliedDefaultGyro = true
            controller.setGyroEnabled(true)
        }
    }

    LaunchedEffect(glViewRef, renderSnapshot) {
        glViewRef?.updateRenderSnapshot(renderSnapshot)
    }

    // Collect IMU orientation samples strictly while RESUMED and gyro is ON.
    LaunchedEffect(lifecycleOwner, isGyroEnabled, uiState.sensorKind) {
        if (isGyroEnabled && uiState.sensorKind != SensorKind.NONE) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.orientationSamples.collect { sample ->
                    controller.onOrientationSample(sample)
                }
            }
        }
    }

    // Auto-hide controls after 3s idle unless info/menu/sheet is open or an error is shown.
    LaunchedEffect(
        controlsVisible,
        interactionTick,
        showInfoSheet,
        topMenuExpanded,
        showRestitchSheet,
        uiState.errorRes,
        uiState.errorDetail
    ) {
        if (controlsVisible &&
            !showInfoSheet &&
            !topMenuExpanded &&
            !showRestitchSheet &&
            uiState.errorRes == null &&
            uiState.errorDetail == null
        ) {
            delay(CONTROLS_AUTO_HIDE_MS)
            controlsVisible = false
        }
    }

    // Auto-dismiss first-run hint once shown.
    LaunchedEffect(uiState.showFirstRunHint, uiState.isTextureUploaded) {
        if (uiState.showFirstRunHint && uiState.isTextureUploaded) {
            delay(HINT_AUTO_DISMISS_MS)
            viewModel.dismissFirstRunHint()
        }
    }

    LaunchedEffect(viewModel, context) {
        viewModel.events.collect { event ->
            when (event) {
                is ViewerEvent.LaunchShare -> {
                    try {
                        context.startActivity(event.intent)
                    } catch (_: ActivityNotFoundException) {
                        snackbarHostState.showSnackbar(context.getString(R.string.viewer_share_error))
                    }
                }
                is ViewerEvent.LaunchIntent -> {
                    try {
                        context.startActivity(event.intent)
                    } catch (_: ActivityNotFoundException) {
                        snackbarHostState.showSnackbar(context.getString(event.fallbackMessageRes))
                    }
                }
                is ViewerEvent.ShowMessage -> {
                    val msg = if (event.arg != null) {
                        context.getString(event.messageRes, event.arg)
                    } else {
                        context.getString(event.messageRes)
                    }
                    snackbarHostState.showSnackbar(msg)
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, glViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> glViewRef?.onResume()
                Lifecycle.Event.ON_PAUSE -> {
                    controller.stopMotion()
                    glViewRef?.onPause()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.stopMotion()
            glViewRef?.onPause()
            viewModel.detachSurface()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        if (uiState.source != null) {
            AndroidView(
                factory = { ctx ->
                    lateinit var createdView: PanoGlView
                    createdView = PanoGlView(
                        context = ctx,
                        onTouchInput = { ev -> controller.onTouchEvent(ev) },
                        onViewportHeightChanged = { h -> controller.setViewportHeight(h) },
                        onSurfaceReady = { maxTex ->
                            viewModel.onSurfaceReady(maxTex) { bitmap, wrapRepeat ->
                                createdView.uploadTexture(bitmap, wrapRepeat)
                                viewModel.onTextureUploaded()
                            }
                        },
                        onRendererError = { msg -> viewModel.onRendererError(msg) },
                        onFpsUpdated = { fps -> viewModel.onFpsUpdated(fps) }
                    )
                    createdView.updateRenderSnapshot(controller.renderSnapshot.value)
                    glViewRef = createdView
                    createdView
                },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("viewer_gl_surface")
            )
        }

        val errRes = uiState.errorRes
        val errDetail = uiState.errorDetail
        val hasError = errRes != null || errDetail != null

        when {
            hasError -> {
                val baseMsg = if (errRes != null) stringResource(errRes) else ""
                val fullMessage = when {
                    baseMsg.isNotEmpty() && !errDetail.isNullOrBlank() -> "$baseMsg ($errDetail)"
                    baseMsg.isNotEmpty() -> baseMsg
                    else -> errDetail.orEmpty()
                }
                Surface(
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.92f),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        ErrorState(
                            message = fullMessage,
                            onRetry = if (uiState.source != null) viewModel::retry else onBack
                        )
                    }
                }
            }
            uiState.isLoading || !uiState.isTextureUploaded -> {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize()
                ) {
                    LoadingState()
                }
            }
        }

        val canUseControls = uiState.source != null && !hasError

        ViewerTopOverlay(
            visible = controlsVisible || hasError,
            reduceMotion = reduceMotion,
            showActions = canUseControls,
            canOpenFullRes = uiState.canOpenFullRes,
            showSaveToPhotos = uiState.showSaveToPhotos,
            canRestitch = uiState.canRestitch,
            menuExpanded = topMenuExpanded,
            onMenuExpandedChange = { expanded ->
                interactionTick++
                topMenuExpanded = expanded
            },
            onBack = onBack,
            onInfo = {
                interactionTick++
                showInfoSheet = true
            },
            onShare = {
                interactionTick++
                viewModel.shareCurrentSphere(chooserTitle)
            },
            onOpenFullResolution = {
                interactionTick++
                viewModel.openFullResolution()
            },
            onSaveToPhotos = {
                interactionTick++
                val ts = uiState.sessionSummary?.createdAtEpochMs ?: System.currentTimeMillis()
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
                saveDocumentLauncher.launch("SphereCam_$stamp.jpg")
            },
            onRestitch = {
                interactionTick++
                showRestitchSheet = true
            },
            modifier = Modifier.align(Alignment.TopCenter)
        )

        if (canUseControls) {
            ViewerBottomOverlay(
                visible = controlsVisible,
                reduceMotion = reduceMotion,
                projection = viewState.projection,
                isGyroEnabled = isGyroEnabled,
                sensorKind = uiState.sensorKind,
                onSelectProjection = { mode ->
                    interactionTick++
                    controller.setProjection(mode)
                },
                onToggleGyro = {
                    interactionTick++
                    val next = !isGyroEnabled
                    controller.setGyroEnabled(next)
                    viewModel.onGyroToggled(next)
                },
                onRecenter = {
                    interactionTick++
                    controller.recenter()
                },
                onReset = {
                    interactionTick++
                    controller.reset()
                },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        AnimatedVisibility(
            visible = uiState.showFirstRunHint && uiState.isTextureUploaded && !hasError,
            enter = if (reduceMotion) fadeIn(tween(0)) else fadeIn(),
            exit = if (reduceMotion) fadeOut(tween(0)) else fadeOut(),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(Dimens.Space24)
        ) {
            Surface(
                color = HudPillBg,
                contentColor = Color.White,
                shape = RoundedCornerShape(Dimens.RadiusLarge)
            ) {
                Text(
                    text = stringResource(R.string.viewer_hint_drag_pinch),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(horizontal = Dimens.Space16, vertical = Dimens.Space12)
                )
            }
        }

        if (BuildConfig.DEBUG && canUseControls && !controlsVisible) {
            val hudText = if (viewState.projection == ProjectionMode.LITTLE_PLANET) {
                stringResource(
                    R.string.viewer_hud_planet_format,
                    viewState.fovYDeg,
                    viewState.yawDeg,
                    uiState.fps
                )
            } else {
                stringResource(
                    R.string.viewer_hud_format,
                    viewState.yawDeg,
                    viewState.pitchDeg,
                    viewState.fovYDeg,
                    uiState.fps
                )
            }
            Surface(
                color = HudPillBg,
                contentColor = Color.White,
                shape = RoundedCornerShape(Dimens.RadiusSmall),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .padding(Dimens.Space16)
                    .testTag("viewer_debug_hud")
            ) {
                Text(
                    text = hudText,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = Dimens.Space12, vertical = Dimens.Space8)
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
        )
    }

    if (showInfoSheet) {
        InfoSheet(
            imageWidth = uiState.imageWidth,
            imageHeight = uiState.imageHeight,
            fileSizeBytes = uiState.fileSizeBytes,
            createdAtEpochMs = uiState.sessionSummary?.createdAtEpochMs,
            gpano = uiState.gpano,
            presetName = uiState.presetName,
            stitchReport = uiState.stitchReport,
            reportWarnings = uiState.reportWarnings,
            onDismiss = {
                interactionTick++
                showInfoSheet = false
            }
        )
    }

    if (showRestitchSheet) {
        val currentPreset = uiState.presetName?.let { raw ->
            runCatching { QualityPreset.valueOf(raw) }.getOrNull()
        } ?: uiState.defaultPreset
        PresetSheet(
            isRestitch = true,
            hasExistingMediaUri = !uiState.mediaUri.isNullOrBlank(),
            initialPreset = currentPreset,
            initialJpegQualitySetting = uiState.defaultJpegQualitySetting,
            onConfirm = { preset, quality, keepBoth ->
                showRestitchSheet = false
                interactionTick++
                pendingRestitchParams = Triple(preset, quality, keepBoth)
                stitchTrigger(uiState.sessionSummary?.sessionId.orEmpty())
            },
            onDismiss = {
                interactionTick++
                showRestitchSheet = false
            }
        )
    }
}
