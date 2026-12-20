package app.spherecam.ui.settings.licenses

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.core.licenses.LicenseComponent
import app.spherecam.ui.components.ErrorState
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.components.SphereTopBar
import app.spherecam.ui.theme.Dimens
import kotlinx.coroutines.launch

private val MaxDetailWidth = 680.dp

@Composable
fun LicenseDetailScreen(
    component: LicenseComponent,
    licenseTextState: LicenseTextState,
    onRetryLoadText: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val noBrowserMessage = stringResource(R.string.licenses_no_browser_snackbar)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            SphereTopBar(
                title = component.name,
                onBack = onBack
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = MaxDetailWidth)
                    .verticalScroll(rememberScrollState())
                    .padding(PaddingValues(Dimens.Space16)),
                verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
            ) {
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
                        verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.licenses_version_label, component.version),
                                style = MaterialTheme.typography.titleMedium
                            )
                            SpdxBadge(spdx = component.spdx)
                        }
                        Text(
                            text = component.copyright,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.licenses_used_in_format, component.usedIn),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = Dimens.Space4),
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                        )
                        Text(
                            text = component.url,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(component.url))
                                val canHandle = intent.resolveActivity(context.packageManager) != null
                                if (!canHandle) {
                                    scope.launch { snackbarHostState.showSnackbar(noBrowserMessage) }
                                } else {
                                    try {
                                        context.startActivity(intent)
                                    } catch (_: ActivityNotFoundException) {
                                        scope.launch { snackbarHostState.showSnackbar(noBrowserMessage) }
                                    }
                                }
                            },
                            modifier = Modifier
                                .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                                .testTag("button_open_license_url")
                        ) {
                            Text(text = stringResource(R.string.licenses_open_in_browser))
                        }
                    }
                }

                val noticeText = component.notice
                if (!noticeText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(Dimens.RadiusLarge),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 1.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(Dimens.Space16)
                        ) {
                            Text(
                                text = stringResource(R.string.licenses_notice_heading),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Spacer(modifier = Modifier.height(Dimens.Space8))
                            Text(
                                text = noticeText,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontFamily = FontFamily.Monospace
                                )
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(Dimens.RadiusLarge),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Dimens.Space16)
                    ) {
                        Text(
                            text = stringResource(R.string.licenses_full_text_heading),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(Dimens.Space8))
                        when (licenseTextState) {
                            LicenseTextState.Idle,
                            LicenseTextState.Loading -> LoadingState()
                            is LicenseTextState.Loaded -> {
                                Text(
                                    text = licenseTextState.text,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("license_full_text")
                                )
                            }
                            is LicenseTextState.MissingFile -> {
                                Text(
                                    text = stringResource(
                                        R.string.licenses_missing_file_message,
                                        licenseTextState.fileName
                                    ),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            is LicenseTextState.Error -> {
                                ErrorState(
                                    message = licenseTextState.message,
                                    onRetry = onRetryLoadText
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SpdxBadge(spdx: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(Dimens.RadiusSmall),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier
    ) {
        Text(
            text = spdx,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = Dimens.Space8, vertical = Dimens.Space4)
        )
    }
}
