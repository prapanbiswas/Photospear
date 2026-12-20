package app.spherecam.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import app.spherecam.R
import app.spherecam.ui.theme.SphereCamTheme

@Composable
fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    isDestructive: Boolean = false
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = title, style = MaterialTheme.typography.titleLarge) },
        text = { Text(text = body, style = MaterialTheme.typography.bodyLarge) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = confirmLabel,
                    color = if (isDestructive) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.action_cancel))
            }
        }
    )
}

@Preview(showBackground = true)
@Composable
private fun ConfirmDialogLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface {
            ConfirmDialog(
                title = "Delete?",
                body = "Remove selected items.",
                confirmLabel = "Delete",
                onConfirm = {},
                onDismiss = {},
                isDestructive = true
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun ConfirmDialogDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            ConfirmDialog(
                title = "Delete?",
                body = "Remove selected items.",
                confirmLabel = "Delete",
                onConfirm = {},
                onDismiss = {},
                isDestructive = true
            )
        }
    }
}
