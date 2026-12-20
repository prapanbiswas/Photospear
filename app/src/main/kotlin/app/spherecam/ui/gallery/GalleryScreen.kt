package app.spherecam.ui.gallery

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spherecam.R
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionSummary
import app.spherecam.core.stitch.DeletePlan
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.ui.components.EmptyState
import app.spherecam.ui.components.ErrorState
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.components.SphereTopBar
import app.spherecam.ui.permissions.rememberStitchTrigger
import app.spherecam.ui.stitch.PresetSheet
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme
import kotlinx.coroutines.launch

private data class PendingPresetTarget(
    val sessionId: String,
    val isRestitch: Boolean,
    val hasExistingMediaUri: Boolean
)

@Composable
fun GalleryScreen(
    viewModel: GalleryViewModel,
    onOpenViewer: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notStitchedMsg = stringResource(R.string.gallery_not_stitched_snackbar)

    var pendingSheetTarget by remember { mutableStateOf<PendingPresetTarget?>(null) }
    var pendingConfirmedParams by remember {
        mutableStateOf<Triple<QualityPreset, Int, Boolean>?>(null)
    }
    var pendingRemainingMediaUris by remember { mutableStateOf<List<String>>(emptyList()) }

    val mediaDeleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val granted = result.resultCode == Activity.RESULT_OK
        val remaining = pendingRemainingMediaUris
        pendingRemainingMediaUris = emptyList()
        viewModel.continueMediaStoreDelete(remaining, granted)
    }

    val stitchTrigger = rememberStitchTrigger { sessionId ->
        val params = pendingConfirmedParams
        pendingConfirmedParams = null
        if (params != null) {
            viewModel.stitchSession(
                sessionId = sessionId,
                preset = params.first,
                jpegQuality = params.second,
                keepBothOnExport = params.third
            )
        }
    }

    LaunchedEffect(viewModel, context) {
        viewModel.events.collect { event ->
            when (event) {
                is GalleryEvent.ShowMessage -> {
                    val msg = if (event.arg != null) {
                        context.getString(event.messageRes, event.arg)
                    } else {
                        context.getString(event.messageRes)
                    }
                    snackbarHostState.showSnackbar(msg)
                }
                is GalleryEvent.LaunchMediaDelete -> {
                    pendingRemainingMediaUris = event.remainingUris
                    mediaDeleteLauncher.launch(
                        IntentSenderRequest.Builder(event.intentSender).build()
                    )
                }
            }
        }
    }

    GalleryContent(
        state = state,
        snackbarHostState = snackbarHostState,
        onSelectFilter = viewModel::setFilter,
        onRefresh = viewModel::refresh,
        onSessionClick = { session ->
            if (state.isSelectionMode) {
                viewModel.toggleSelection(session.sessionId)
            } else if (session.status == SessionStatus.DONE) {
                onOpenViewer(session.sessionId)
            } else {
                scope.launch {
                    snackbarHostState.showSnackbar(notStitchedMsg)
                }
            }
        },
        onSessionLongClick = { session ->
            viewModel.toggleSelection(session.sessionId)
        },
        onOpenStitchSheet = { session ->
            pendingSheetTarget = PendingPresetTarget(
                sessionId = session.sessionId,
                isRestitch = session.status == SessionStatus.DONE,
                hasExistingMediaUri = !session.mediaUri.isNullOrBlank()
            )
        },
        onSelectAll = viewModel::selectAll,
        onClearSelection = viewModel::clearSelection,
        onRequestDelete = viewModel::requestDeleteConfirmation,
        onDismissDelete = viewModel::dismissDeleteConfirmation,
        onConfirmDelete = viewModel::confirmDeleteSelected,
        modifier = modifier
    )

    val sheetTarget = pendingSheetTarget
    if (sheetTarget != null) {
        PresetSheet(
            isRestitch = sheetTarget.isRestitch,
            hasExistingMediaUri = sheetTarget.hasExistingMediaUri,
            initialPreset = state.defaultPreset,
            initialJpegQualitySetting = state.defaultJpegQualitySetting,
            onConfirm = { preset, quality, keepBoth ->
                pendingSheetTarget = null
                pendingConfirmedParams = Triple(preset, quality, keepBoth)
                stitchTrigger(sheetTarget.sessionId)
            },
            onDismiss = { pendingSheetTarget = null }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GalleryContent(
    state: GalleryUiState,
    snackbarHostState: SnackbarHostState,
    onSelectFilter: (GalleryFilter) -> Unit,
    onRefresh: () -> Unit,
    onSessionClick: (SessionSummary) -> Unit,
    onSessionLongClick: (SessionSummary) -> Unit,
    onOpenStitchSheet: (SessionSummary) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onRequestDelete: () -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxSize()) {
        if (state.isSelectionMode) {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.gallery_selection_count, state.selectedIds.size),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClearSelection) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.action_close)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onSelectAll) {
                        Icon(
                            painter = painterResource(R.drawable.ic_select_all),
                            contentDescription = stringResource(R.string.action_select_all)
                        )
                    }
                    IconButton(onClick = onRequestDelete) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = stringResource(R.string.action_delete)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            )
        } else {
            SphereTopBar(title = stringResource(R.string.gallery_title))
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = Dimens.Space16, vertical = Dimens.Space8),
            horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
            modifier = Modifier.fillMaxWidth()
        ) {
            items(GalleryFilter.entries, key = { it.name }) { filter ->
                val label = when (filter) {
                    GalleryFilter.ALL -> stringResource(R.string.gallery_filter_all)
                    GalleryFilter.DONE -> stringResource(R.string.gallery_filter_done)
                    GalleryFilter.RAW -> stringResource(R.string.gallery_filter_raw)
                    GalleryFilter.WORKING -> stringResource(R.string.gallery_filter_working)
                    GalleryFilter.FAILED -> stringResource(R.string.gallery_filter_failed)
                }
                FilterChip(
                    selected = state.filter == filter,
                    onClick = { onSelectFilter(filter) },
                    label = { Text(label) }
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize()
            ) {
                when {
                    state.isLoading -> LoadingState(modifier = Modifier.align(Alignment.Center))
                    state.errorMessage != null -> ErrorState(
                        message = state.errorMessage,
                        onRetry = onRefresh,
                        modifier = Modifier.align(Alignment.Center)
                    )
                    state.sessions.isEmpty() -> EmptyState(
                        iconRes = R.drawable.ic_gallery,
                        title = stringResource(R.string.gallery_empty_title),
                        body = stringResource(R.string.gallery_empty_body),
                        modifier = Modifier.align(Alignment.Center)
                    )
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(Dimens.GalleryGridMinWidth),
                            contentPadding = PaddingValues(Dimens.Space16),
                            horizontalArrangement = Arrangement.spacedBy(Dimens.Space12),
                            verticalArrangement = Arrangement.spacedBy(Dimens.Space12),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(state.sessions, key = { it.sessionId }) { session ->
                                val canStitch = !state.isSelectionMode &&
                                    (session.status == SessionStatus.CAPTURED ||
                                        session.status == SessionStatus.FAILED ||
                                        session.status == SessionStatus.CANCELLED)
                                val canRestitch = !state.isSelectionMode && session.status == SessionStatus.DONE
                                SessionCard(
                                    summary = session,
                                    isSelected = session.sessionId in state.selectedIds,
                                    isSelectionMode = state.isSelectionMode,
                                    onClick = { onSessionClick(session) },
                                    onLongClick = { onSessionLongClick(session) },
                                    onStitchNow = if (canStitch) {
                                        { onOpenStitchSheet(session) }
                                    } else {
                                        null
                                    },
                                    onRestitch = if (canRestitch) {
                                        { onOpenStitchSheet(session) }
                                    } else {
                                        null
                                    }
                                )
                            }
                        }
                    }
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }

    val deletePlan = state.deletePlanPreview
    if (deletePlan != null) {
        GalleryDeleteConfirmDialog(
            plan = deletePlan,
            onConfirm = onConfirmDelete,
            onDismiss = onDismissDelete
        )
    }
}

@Composable
private fun GalleryDeleteConfirmDialog(
    plan: DeletePlan,
    onConfirm: (alsoDeleteExportedPhotos: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var alsoDeleteExported by remember(plan) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.gallery_delete_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.Space8)) {
                Text(
                    text = stringResource(R.string.gallery_delete_body, plan.sessionIdsToDelete.size),
                    style = MaterialTheme.typography.bodyLarge
                )
                if (plan.hasActiveJobs) {
                    Text(
                        text = stringResource(R.string.gallery_delete_active_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (plan.hasExportedPhotos) {
                    Spacer(modifier = Modifier.height(Dimens.Space4))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { alsoDeleteExported = !alsoDeleteExported },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = alsoDeleteExported,
                            onCheckedChange = { alsoDeleteExported = it },
                            modifier = Modifier.testTag("gallery_delete_exported_checkbox")
                        )
                        Text(
                            text = stringResource(R.string.gallery_delete_also_exported),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(alsoDeleteExported) },
                modifier = Modifier.testTag("gallery_delete_confirm_button")
            ) {
                Text(
                    text = stringResource(R.string.action_delete),
                    color = MaterialTheme.colorScheme.error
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
private fun GalleryLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface {
            GalleryContent(
                state = GalleryUiState(isLoading = false),
                snackbarHostState = remember { SnackbarHostState() },
                onSelectFilter = {},
                onRefresh = {},
                onSessionClick = {},
                onSessionLongClick = {},
                onOpenStitchSheet = {},
                onSelectAll = {},
                onClearSelection = {},
                onRequestDelete = {},
                onDismissDelete = {},
                onConfirmDelete = {}
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun GalleryDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            GalleryContent(
                state = GalleryUiState(isLoading = false),
                snackbarHostState = remember { SnackbarHostState() },
                onSelectFilter = {},
                onRefresh = {},
                onSessionClick = {},
                onSessionLongClick = {},
                onOpenStitchSheet = {},
                onSelectAll = {},
                onClearSelection = {},
                onRequestDelete = {},
                onDismissDelete = {},
                onConfirmDelete = {}
            )
        }
    }
}
