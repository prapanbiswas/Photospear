package app.spherecam.ui.permissions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * Wraps a "Stitch now" action with a first-time runtime request for `POST_NOTIFICATIONS` on
 * Android 13+ (API 33+). Denial never blocks stitching — it only hides status notifications.
 */
@Composable
fun rememberStitchTrigger(
    onProceed: (String) -> Unit
): (String) -> Unit {
    val context = LocalContext.current
    val permission = remember { notificationPermissionOrNull() }
    var askedOnce by rememberSaveable { mutableStateOf(false) }
    var pendingSessionId by rememberSaveable { mutableStateOf<String?>(null) }

    val requester = if (permission != null) {
        rememberPermissionRequester(permission) {
            val target = pendingSessionId
            pendingSessionId = null
            if (target != null) {
                onProceed(target)
            }
        }
    } else {
        null
    }

    return remember(context, permission, requester, onProceed) {
        { sessionId: String ->
            if (permission == null || askedOnce || context.hasNotificationPermission()) {
                onProceed(sessionId)
            } else {
                askedOnce = true
                pendingSessionId = sessionId
                requester?.request()
            }
        }
    }
}
