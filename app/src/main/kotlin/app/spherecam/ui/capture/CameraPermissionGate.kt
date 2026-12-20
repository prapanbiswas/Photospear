package app.spherecam.ui.capture

import android.Manifest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.spherecam.R
import app.spherecam.ui.components.PrimaryButton
import app.spherecam.ui.permissions.findActivity
import app.spherecam.ui.permissions.hasPermission
import app.spherecam.ui.permissions.openAppSettings
import app.spherecam.ui.permissions.rememberPermissionRequester
import app.spherecam.ui.permissions.shouldShowRationale
import app.spherecam.ui.theme.Dimens

private val MAX_GATE_WIDTH = 400.dp

/**
 * Runtime `CAMERA` permission gate handling first-request rationale, one-time denial retry,
 * permanent-denial settings redirect, and `ON_RESUME` re-checks when returning from Settings.
 */
@Composable
fun CameraPermissionGate(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    var hasCameraPermission by remember {
        mutableStateOf(context.hasPermission(Manifest.permission.CAMERA))
    }
    var hasRequestedOnce by rememberSaveable { mutableStateOf(false) }

    val requester = rememberPermissionRequester(Manifest.permission.CAMERA) { granted ->
        hasRequestedOnce = true
        hasCameraPermission = granted || context.hasPermission(Manifest.permission.CAMERA)
    }

    LifecycleResumeEffect(context) {
        hasCameraPermission = context.hasPermission(Manifest.permission.CAMERA)
        onPauseOrDispose {}
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (hasCameraPermission) {
            content()
        } else {
            val showRationale = activity?.shouldShowRationale(Manifest.permission.CAMERA) == true
            val permanentlyDenied = hasRequestedOnce && !showRationale

            val titleRes: Int
            val bodyRes: Int
            val buttonRes: Int
            val buttonTag: String

            when {
                permanentlyDenied -> {
                    titleRes = R.string.camera_permission_perm_denied_title
                    bodyRes = R.string.camera_permission_perm_denied_body
                    buttonRes = R.string.action_open_settings
                    buttonTag = "camera_permission_open_settings_button"
                }

                showRationale -> {
                    titleRes = R.string.camera_permission_denied_title
                    bodyRes = R.string.camera_permission_denied_body
                    buttonRes = R.string.camera_permission_try_again
                    buttonTag = "camera_permission_retry_button"
                }

                else -> {
                    titleRes = R.string.camera_permission_rationale_title
                    bodyRes = R.string.camera_permission_rationale_body
                    buttonRes = R.string.camera_permission_allow
                    buttonTag = "camera_permission_allow_button"
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(Dimens.Space24),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = MAX_GATE_WIDTH)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_camera),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space16))
                    Text(
                        text = stringResource(titleRes),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space8))
                    Text(
                        text = stringResource(bodyRes),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(Dimens.Space24))
                    PrimaryButton(
                        text = stringResource(buttonRes),
                        onClick = {
                            if (permanentlyDenied) {
                                openAppSettings(context)
                            } else {
                                hasRequestedOnce = true
                                requester.request()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(buttonTag)
                    )
                }
            }
        }
    }
}
