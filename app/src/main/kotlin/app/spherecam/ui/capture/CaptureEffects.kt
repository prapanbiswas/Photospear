package app.spherecam.ui.capture

import android.content.pm.ActivityInfo
import android.media.MediaActionSound
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.spherecam.ui.components.findActivity
import kotlinx.coroutines.flow.Flow

/**
 * Returns true when system "Remove animations" / "Reduce motion" is active
 * (`Settings.Global.ANIMATOR_DURATION_SCALE == 0`).
 */
@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        val scale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        }.getOrDefault(1f)
        scale == 0f
    }
}

/**
 * Requests portrait orientation while capture is active and restores [ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED]
 * on disposal so other routes keep adaptive orientation behavior.
 */
@Composable
fun PortraitLockEffect() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val activity = context.findActivity()
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

/**
 * Keeps the screen awake while capture is visible and clears the window flag on disposal.
 */
@Composable
fun KeepScreenOnEffect() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}

/**
 * Invokes [onLifecycleStop] on `ON_STOP` (to release sensors/camera) and [onLifecycleStart] on
 * `ON_START` (to reopen the camera preview when returning from background).
 */
@Composable
fun CaptureLifecycleEffect(
    onLifecycleStop: () -> Unit,
    onLifecycleStart: () -> Unit = {}
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, onLifecycleStop, onLifecycleStart) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> onLifecycleStart()
                Lifecycle.Event.ON_STOP -> onLifecycleStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
}

/**
 * Collects one-shot [CaptureUiEvent]s for haptic feedback (without requiring `VIBRATE` permission),
 * [MediaActionSound] shutter audio, snackbar messages, shot flash trigger, and navigation actions.
 */
@Composable
fun CaptureFeedbackEffect(
    uiEvents: Flow<CaptureUiEvent>,
    snackbarHostState: SnackbarHostState,
    onShotSavedFlash: () -> Unit,
    onNavigateBack: () -> Unit,
    onOpenGallery: () -> Unit,
    onCaptureAgain: () -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val shutterSound = remember {
        runCatching {
            MediaActionSound().apply {
                load(MediaActionSound.SHUTTER_CLICK)
            }
        }.getOrNull()
    }

    DisposableEffect(shutterSound) {
        onDispose {
            runCatching { shutterSound?.release() }
        }
    }

    LaunchedEffect(uiEvents, context) {
        uiEvents.collect { event ->
            when (event) {
                CaptureUiEvent.HapticHoldStarted -> {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }

                CaptureUiEvent.HapticShotSaved -> {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onShotSavedFlash()
                }

                CaptureUiEvent.PlayShutterSound -> {
                    runCatching { shutterSound?.play(MediaActionSound.SHUTTER_CLICK) }
                }

                is CaptureUiEvent.ShowSnackbar -> {
                    val message = if (event.argInt != null) {
                        context.getString(event.messageResId, event.argInt)
                    } else {
                        context.getString(event.messageResId)
                    }
                    snackbarHostState.showSnackbar(message)
                }

                CaptureUiEvent.NavigateBack -> onNavigateBack()
                CaptureUiEvent.OpenGallery -> onOpenGallery()
                CaptureUiEvent.CaptureAgain -> onCaptureAgain()
            }
        }
    }
}
