package app.spherecam.ui.settings.licenses

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spherecam.R
import app.spherecam.core.licenses.LicenseComponent
import app.spherecam.ui.components.EmptyState
import app.spherecam.ui.components.ErrorState
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.components.SphereTopBar
import app.spherecam.ui.theme.Dimens

private val MaxLicensesWidth = 680.dp

@Composable
fun LicensesScreen(
    viewModel: LicensesViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val selected = uiState.selectedComponent

    if (selected != null) {
        BackHandler {
            viewModel.clearSelection()
        }
        LicenseDetailScreen(
            component = selected,
            licenseTextState = uiState.licenseTextState,
            onRetryLoadText = { viewModel.selectComponent(selected) },
            onBack = { viewModel.clearSelection() },
            modifier = modifier
        )
        return
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            SphereTopBar(
                title = stringResource(R.string.route_licenses_title),
                onBack = onBack
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = MaxLicensesWidth)
            ) {
                OutlinedTextField(
                    value = uiState.searchQuery,
                    onValueChange = viewModel::onSearchQueryChanged,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(R.string.licenses_search_hint)) },
                    trailingIcon = {
                        if (uiState.searchQuery.isNotEmpty()) {
                            IconButton(
                                onClick = { viewModel.onSearchQueryChanged("") },
                                modifier = Modifier.testTag("button_clear_license_search")
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.action_clear_search)
                                )
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Dimens.Space16, vertical = Dimens.Space8)
                        .testTag("input_license_search")
                )

                when {
                    uiState.isLoading -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LoadingState()
                        }
                    }
                    uiState.errorMessage != null -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            ErrorState(
                                message = uiState.errorMessage ?: stringResource(R.string.licenses_load_error),
                                onRetry = viewModel::loadIndex
                            )
                        }
                    }
                    uiState.filteredComponents.isEmpty() -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            EmptyState(
                                iconRes = R.drawable.ic_info,
                                title = stringResource(R.string.licenses_empty_title),
                                body = stringResource(R.string.licenses_empty_body)
                            )
                        }
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = Dimens.Space16,
                                end = Dimens.Space16,
                                top = Dimens.Space4,
                                bottom = Dimens.Space24
                            ),
                            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
                        ) {
                            items(
                                items = uiState.filteredComponents,
                                key = { it.id }
                            ) { component ->
                                LicenseComponentRow(
                                    component = component,
                                    onClick = { viewModel.selectComponent(component) }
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
private fun LicenseComponentRow(
    component: LicenseComponent,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
            .testTag("license_row_${component.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.Space16, vertical = Dimens.Space12),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = Dimens.Space12)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = component.name,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = component.version,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(Dimens.Space4))
                Text(
                    text = stringResource(R.string.licenses_used_in_format, component.usedIn),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SpdxBadge(spdx = component.spdx)
        }
    }
}
