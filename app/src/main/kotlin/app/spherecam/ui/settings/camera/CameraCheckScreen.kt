package app.spherecam.ui.settings.camera

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spherecam.R
import app.spherecam.camera.ControllerState
import app.spherecam.ui.capture.CameraPermissionGate
import app.spherecam.ui.capture.CameraPreview
import app.spherecam.ui.components.EmptyState
import app.spherecam.ui.components.ErrorState
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.components.PrimaryButton
import app.spherecam.ui.components.SphereTopBar
import app.spherecam.ui.theme.Dimens
import kotlinx.coroutines.launch

private const val PREVIEW_ASPECT_3_4 = 3f / 4f
private val MAX_CONTENT_WIDTH = 560.dp

@Composable
fun CameraCheckScreen(
    viewModel: CameraCheckViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            SphereTopBar(
                title = stringResource(R.string.route_camera_check_title),
                onBack = onBack
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        CameraPermissionGate(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            CameraDiagnosticsBody(
                viewModel = viewModel,
                snackbarHostState = snackbarHostState,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun CameraDiagnosticsBody(
    viewModel: CameraCheckViewModel,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onStart()
                Lifecycle.Event.ON_STOP -> viewModel.onStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            viewModel.onStart()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onStop()
        }
    }

    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val controllerState by viewModel.controllerState.collectAsStateWithLifecycle()
    val live by viewModel.liveInfo.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val copiedMsg = stringResource(R.string.camera_check_copied_snackbar)
    val reportLabel = stringResource(R.string.camera_check_report_label)

    when {
        state.isLoading -> {
            Box(modifier = modifier, contentAlignment = Alignment.Center) {
                LoadingState()
            }
        }

        state.noSuitableCamera -> {
            Box(modifier = modifier, contentAlignment = Alignment.Center) {
                EmptyState(
                    iconRes = R.drawable.ic_camera,
                    title = stringResource(R.string.route_camera_check_title),
                    body = stringResource(R.string.camera_check_no_camera)
                )
            }
        }

        state.errorReason != null && state.resolvedCamera == null -> {
            Box(modifier = modifier, contentAlignment = Alignment.Center) {
                ErrorState(
                    message = stringResource(R.string.camera_check_error, state.errorReason!!.name),
                    onRetry = viewModel::onStart
                )
            }
        }

        else -> {
            val resolved = state.resolvedCamera ?: return
            val reportText = viewModel.buildReportText(state, live)
            val colorScheme = MaterialTheme.colorScheme

            Column(
                modifier = modifier
                    .verticalScroll(rememberScrollState())
                    .padding(PaddingValues(Dimens.Space16)),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space16)
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(max = MAX_CONTENT_WIDTH)
                        .fillMaxWidth()
                        .aspectRatio(PREVIEW_ASPECT_3_4)
                        .clip(RoundedCornerShape(Dimens.RadiusLarge))
                        .background(colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    CameraPreview(
                        controller = viewModel.controller,
                        previewSize = resolved.previewSize,
                        sensorOrientation = resolved.description.sensorOrientation,
                        modifier = Modifier.fillMaxSize()
                    )

                    when (val cs = controllerState) {
                        ControllerState.Opening -> {
                            Surface(
                                shape = RoundedCornerShape(Dimens.RadiusMedium),
                                color = colorScheme.surface.copy(alpha = 0.85f)
                            ) {
                                Column(
                                    modifier = Modifier.padding(Dimens.Space16),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
                                ) {
                                    CircularProgressIndicator(color = colorScheme.primary)
                                    Text(
                                        text = stringResource(R.string.camera_check_state_opening),
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }

                        is ControllerState.Error -> {
                            Surface(
                                shape = RoundedCornerShape(Dimens.RadiusMedium),
                                color = colorScheme.errorContainer
                            ) {
                                Text(
                                    text = stringResource(R.string.camera_check_error, cs.reason.name),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(Dimens.Space12)
                                )
                            }
                        }

                        ControllerState.Closed -> {
                            Surface(
                                shape = RoundedCornerShape(Dimens.RadiusMedium),
                                color = colorScheme.surface.copy(alpha = 0.85f)
                            ) {
                                Text(
                                    text = stringResource(R.string.camera_check_state_closed),
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.padding(Dimens.Space12)
                                )
                            }
                        }

                        ControllerState.Previewing -> Unit
                    }
                }

                Surface(
                    shape = RoundedCornerShape(Dimens.RadiusLarge),
                    color = colorScheme.surface,
                    border = BorderStroke(1.dp, colorScheme.outline),
                    modifier = Modifier
                        .widthIn(max = MAX_CONTENT_WIDTH)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(Dimens.Space16),
                        verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
                    ) {
                        Text(
                            text = reportText,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = colorScheme.onSurface,
                            modifier = Modifier.testTag("camera_diagnostics_report_text")
                        )

                        Spacer(modifier = Modifier.height(Dimens.Space4))

                        PrimaryButton(
                            text = stringResource(R.string.camera_check_copy_report),
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText(reportLabel, reportText))
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(copiedMsg)
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("camera_check_copy_button")
                        )
                    }
                }
            }
        }
    }
}
