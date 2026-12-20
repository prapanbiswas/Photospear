package app.spherecam.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spherecam.R
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionSummary
import app.spherecam.data.rememberSessionThumbnail
import app.spherecam.ui.components.EmptyState
import app.spherecam.ui.components.ErrorState
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.components.MAX_ADAPTIVE_CONTENT_WIDTH
import app.spherecam.ui.components.PrimaryButton
import app.spherecam.ui.components.SectionHeader
import app.spherecam.ui.components.SphereGlyph
import app.spherecam.ui.components.StatusChip
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.LocalSphereColors
import app.spherecam.ui.theme.SphereCamTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TENTHS_PER_PERCENT = 10
private const val TENTHS_MAX = 1000f
private val MaxHomeContentWidth = MAX_ADAPTIVE_CONTENT_WIDTH
private val RecentCardWidth = 176.dp
private val RecentGlyphSize = 56.dp

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onStartCapture: () -> Unit,
    onResumeCapture: (String) -> Unit,
    onOpenViewer: (String) -> Unit,
    onOpenQueue: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notStitchedMsg = stringResource(R.string.gallery_not_stitched_snackbar)

    HomeContent(
        state = state,
        snackbarHostState = snackbarHostState,
        onStartCapture = onStartCapture,
        onResumeCapture = onResumeCapture,
        onDiscardUnfinished = viewModel::discardUnfinished,
        onDismissInterruptedNotice = viewModel::dismissInterruptedNotice,
        onOpenSession = { session ->
            if (session.status == SessionStatus.DONE) {
                onOpenViewer(session.sessionId)
            } else {
                scope.launch { snackbarHostState.showSnackbar(notStitchedMsg) }
            }
        },
        onOpenQueue = onOpenQueue,
        onRetry = viewModel::refresh,
        modifier = modifier
    )
}

@Composable
private fun HomeContent(
    state: HomeUiState,
    snackbarHostState: SnackbarHostState,
    onStartCapture: () -> Unit,
    onResumeCapture: (String) -> Unit,
    onDiscardUnfinished: (String) -> Unit,
    onDismissInterruptedNotice: () -> Unit,
    onOpenSession: (SessionSummary) -> Unit,
    onOpenQueue: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(Dimens.Space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space16),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item(key = "hero") {
                HeroCard(
                    onStartCapture = onStartCapture,
                    modifier = Modifier.widthIn(max = MaxHomeContentWidth)
                )
            }

            val unfinished = state.unfinishedCapture
            if (unfinished != null) {
                item(key = "unfinished_banner") {
                    UnfinishedCaptureBanner(
                        summary = unfinished,
                        onResume = { onResumeCapture(unfinished.sessionId) },
                        onDiscard = { onDiscardUnfinished(unfinished.sessionId) },
                        modifier = Modifier.widthIn(max = MaxHomeContentWidth)
                    )
                }
            }

            if (state.stitchInterruptedNotice) {
                item(key = "stitch_interrupted_notice") {
                    StitchInterruptedBanner(
                        onDismiss = onDismissInterruptedNotice,
                        modifier = Modifier.widthIn(max = MaxHomeContentWidth)
                    )
                }
            }

            if (state.stitchingCount > 0) {
                item(key = "stitching_banner") {
                    StitchingBanner(
                        activeCount = state.stitchingCount,
                        progressTenths = state.aggregateProgressTenths,
                        onClick = onOpenQueue,
                        modifier = Modifier.widthIn(max = MaxHomeContentWidth)
                    )
                }
            }

            when {
                state.isLoading -> {
                    item(key = "loading") {
                        LoadingState(modifier = Modifier.widthIn(max = MaxHomeContentWidth))
                    }
                }
                state.errorMessage != null -> {
                    item(key = "error") {
                        ErrorState(
                            message = state.errorMessage,
                            onRetry = onRetry,
                            modifier = Modifier.widthIn(max = MaxHomeContentWidth)
                        )
                    }
                }
                state.recentSpheres.isEmpty() -> {
                    item(key = "empty") {
                        EmptyState(
                            iconRes = R.drawable.ic_sphere,
                            title = stringResource(R.string.home_empty_title),
                            body = stringResource(R.string.home_empty_body),
                            modifier = Modifier.widthIn(max = MaxHomeContentWidth)
                        )
                    }
                }
                else -> {
                    item(key = "recent_header") {
                        SectionHeader(
                            title = stringResource(R.string.home_recent_spheres),
                            modifier = Modifier.widthIn(max = MaxHomeContentWidth)
                        )
                    }
                    item(key = "recent_row") {
                        LazyRow(
                            modifier = Modifier.widthIn(max = MaxHomeContentWidth),
                            horizontalArrangement = Arrangement.spacedBy(Dimens.Space12)
                        ) {
                            items(state.recentSpheres, key = { it.sessionId }) { summary ->
                                RecentSphereCard(
                                    summary = summary,
                                    onClick = { onOpenSession(summary) }
                                )
                            }
                        }
                    }
                }
            }

            item(key = "tips") {
                CaptureTipsCard(modifier = Modifier.widthIn(max = MaxHomeContentWidth))
            }
        }

        SnackbarHost(hostState = snackbarHostState)
    }
}

@Composable
private fun UnfinishedCaptureBanner(
    summary: SessionSummary,
    onResume: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier
) {
    val planned = summary.plannedFrameCount
    val titleText = if (planned != null && planned > 0) {
        stringResource(R.string.home_unfinished_capture_title, summary.frameCount, planned)
    } else {
        stringResource(R.string.home_unfinished_capture_title_unknown, summary.frameCount)
    }
    val colorScheme = MaterialTheme.colorScheme

    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(
            containerColor = colorScheme.secondaryContainer,
            contentColor = colorScheme.onSecondaryContainer
        ),
        border = BorderStroke(1.dp, colorScheme.outline),
        modifier = modifier
            .fillMaxWidth()
            .testTag("home_unfinished_banner")
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    modifier = Modifier.size(Dimens.IconSize)
                )
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleMedium
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                OutlinedButton(
                    onClick = onDiscard,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = Dimens.MinTouchTarget)
                        .testTag("home_unfinished_discard_button")
                ) {
                    Text(text = stringResource(R.string.home_unfinished_discard))
                }
                Button(
                    onClick = onResume,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = Dimens.MinTouchTarget)
                        .testTag("home_unfinished_resume_button")
                ) {
                    Text(text = stringResource(R.string.home_unfinished_resume))
                }
            }
        }
    }
}

@Composable
private fun HeroCard(
    onStartCapture: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(Dimens.RadiusLarge),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space24),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space12)
            ) {
                SphereGlyph(modifier = Modifier.size(44.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.displayMedium
                    )
                    Text(
                        text = stringResource(R.string.home_hero_promise),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(Dimens.Space4))
            PrimaryButton(
                text = stringResource(R.string.home_start_capture),
                onClick = onStartCapture,
                iconRes = R.drawable.ic_camera,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun StitchInterruptedBanner(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("home_stitch_interrupted_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.Space16, vertical = Dimens.Space12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    modifier = Modifier.size(Dimens.IconSize)
                )
                Text(
                    text = stringResource(R.string.home_stitch_interrupted_notice),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.action_close))
            }
        }
    }
}

@Composable
private fun StitchingBanner(
    activeCount: Int,
    progressTenths: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pct = (progressTenths / TENTHS_PER_PERCENT).coerceIn(0, 100)
    val sphereColors = LocalSphereColors.current
    val bannerCd = stringResource(R.string.cd_stitch_queue_banner, activeCount)

    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(
            containerColor = sphereColors.workingContainer,
            contentColor = sphereColors.workingContent
        ),
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = bannerCd }
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space8)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_queue),
                        contentDescription = null,
                        modifier = Modifier.size(Dimens.IconSize)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.home_stitching_banner_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.home_stitching_banner_summary, activeCount, pct),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(Dimens.IconSize)
                )
            }
            LinearProgressIndicator(
                progress = { (progressTenths / TENTHS_MAX).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun RecentSphereCard(
    summary: SessionSummary,
    onClick: () -> Unit
) {
    val dateLabel = remember(summary.createdAtEpochMs) {
        SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(summary.createdAtEpochMs))
    }
    val statusLabel = statusLabelFor(summary.status, summary.progressTenths)
    val outW = summary.outputWidth
    val outH = summary.outputHeight
    val cardCd = if (summary.status == SessionStatus.DONE && outW != null && outH != null) {
        stringResource(R.string.cd_session_card_done, dateLabel, statusLabel, outW, outH)
    } else {
        stringResource(R.string.cd_session_card_status, dateLabel, statusLabel)
    }

    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .width(RecentCardWidth)
            .semantics(mergeDescendants = true) { contentDescription = cardCd }
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space12),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            val recentThumb = rememberSessionThumbnail(summary.thumbPath)
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(Dimens.RadiusSmall),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(88.dp)
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    if (recentThumb != null) {
                        Image(
                            bitmap = recentThumb,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        SphereGlyph(modifier = Modifier.size(RecentGlyphSize))
                    }
                }
            }
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space4)
            ) {
                Text(
                    text = dateLabel,
                    style = MaterialTheme.typography.titleMedium
                )
                StatusChip(
                    status = summary.status,
                    progressTenths = summary.progressTenths
                )
            }
            Text(
                text = pluralStringResource(R.plurals.frames_count, summary.frameCount, summary.frameCount),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CaptureTipsCard(modifier: Modifier = Modifier) {
    val tips = listOf(
        stringResource(R.string.home_tip_1),
        stringResource(R.string.home_tip_2),
        stringResource(R.string.home_tip_3)
    )
    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            Text(
                text = stringResource(R.string.home_tips_title),
                style = MaterialTheme.typography.titleMedium
            )
            tips.forEachIndexed { idx, tip ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                    verticalAlignment = Alignment.Top
                ) {
                    Text(
                        text = "${idx + 1}.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = tip,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun statusLabelFor(status: SessionStatus, progressTenths: Int): String = when (status) {
    SessionStatus.DONE -> stringResource(R.string.status_done)
    SessionStatus.STITCHING -> stringResource(R.string.status_stitching_pct, (progressTenths / TENTHS_PER_PERCENT).coerceIn(0, 100))
    SessionStatus.QUEUED -> stringResource(R.string.status_queued)
    SessionStatus.CAPTURED -> stringResource(R.string.status_raw)
    SessionStatus.CAPTURING -> stringResource(R.string.status_capturing)
    SessionStatus.FAILED -> stringResource(R.string.status_failed)
    SessionStatus.CANCELLED -> stringResource(R.string.status_cancelled)
}

@Preview(showBackground = true)
@Composable
private fun HomeLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface {
            HomeContent(
                state = HomeUiState(isLoading = false),
                snackbarHostState = remember { SnackbarHostState() },
                onStartCapture = {},
                onResumeCapture = {},
                onDiscardUnfinished = {},
                onDismissInterruptedNotice = {},
                onOpenSession = {},
                onOpenQueue = {},
                onRetry = {}
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            HomeContent(
                state = HomeUiState(
                    isLoading = false,
                    stitchingCount = 2,
                    aggregateProgressTenths = 420
                ),
                snackbarHostState = remember { SnackbarHostState() },
                onStartCapture = {},
                onResumeCapture = {},
                onDiscardUnfinished = {},
                onDismissInterruptedNotice = {},
                onOpenSession = {},
                onOpenQueue = {},
                onRetry = {}
            )
        }
    }
}
