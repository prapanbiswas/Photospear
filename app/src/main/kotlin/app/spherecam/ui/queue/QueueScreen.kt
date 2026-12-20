package app.spherecam.ui.queue

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spherecam.R
import app.spherecam.core.stitch.GatePauseReason
import app.spherecam.core.stitch.JobState
import app.spherecam.data.rememberSessionThumbnail
import app.spherecam.ui.components.EmptyState
import app.spherecam.ui.components.ErrorState
import app.spherecam.ui.components.LoadingState
import app.spherecam.ui.components.MAX_ADAPTIVE_CONTENT_WIDTH
import app.spherecam.ui.components.SectionHeader
import app.spherecam.ui.components.SphereGlyph
import app.spherecam.ui.components.SphereTopBar
import app.spherecam.ui.components.WindowWidthClass
import app.spherecam.ui.components.rememberWindowWidthClass
import app.spherecam.ui.theme.Dimens

private const val TENTHS_PER_PERCENT = 10
private const val TENTHS_MAX = 1000f
private val MaxQueueContentWidth = MAX_ADAPTIVE_CONTENT_WIDTH
private val QueueThumbWidth = 88.dp
private val QueueThumbHeight = 44.dp
private val QueueThumbGlyphSize = 28.dp

@Composable
fun QueueScreen(
    viewModel: QueueViewModel,
    onBack: () -> Unit,
    onOpenViewer: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val widthClass = rememberWindowWidthClass()

    Column(modifier = modifier.fillMaxSize()) {
        SphereTopBar(
            title = stringResource(R.string.route_queue_title),
            onBack = onBack
        )

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.isLoading -> {
                    LoadingState(modifier = Modifier.align(Alignment.Center))
                }
                state.errorMessage != null -> {
                    ErrorState(
                        message = state.errorMessage.orEmpty(),
                        onRetry = viewModel::refresh,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                state.isEmpty -> {
                    EmptyState(
                        iconRes = R.drawable.ic_queue,
                        title = stringResource(R.string.queue_empty_title),
                        body = stringResource(R.string.queue_empty_body),
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                widthClass == WindowWidthClass.EXPANDED -> {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = Dimens.Space16),
                        horizontalArrangement = Arrangement.spacedBy(Dimens.Space16)
                    ) {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentPadding = PaddingValues(vertical = Dimens.Space16),
                            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
                        ) {
                            if (state.gateReason != GatePauseReason.NONE && state.queuedJobs.isNotEmpty()) {
                                item(key = "gate_waiting_banner") {
                                    GateWaitingCard(
                                        reason = state.gateReason,
                                        onStartNowAnyway = viewModel::startNowAnyway
                                    )
                                }
                            }
                            val running = state.runningJob
                            if (running != null) {
                                item(key = "header_running") {
                                    SectionHeader(title = stringResource(R.string.queue_section_running))
                                }
                                item(key = "running_${running.job.jobId}") {
                                    RunningJobCard(
                                        item = running,
                                        onCancel = { viewModel.cancelJob(running.job.jobId) }
                                    )
                                }
                            }
                            if (state.queuedJobs.isNotEmpty()) {
                                item(key = "header_queued") {
                                    SectionHeader(title = stringResource(R.string.queue_section_queued))
                                }
                                items(state.queuedJobs, key = { "q_${it.job.jobId}" }) { item ->
                                    QueuedJobCard(
                                        item = item,
                                        onRemove = { viewModel.removeJob(item.job.jobId) }
                                    )
                                }
                            } else if (running == null) {
                                item(key = "no_active_placeholder") {
                                    EmptyState(
                                        iconRes = R.drawable.ic_queue,
                                        title = stringResource(R.string.queue_empty_active_title),
                                        body = stringResource(R.string.queue_empty_body)
                                    )
                                }
                            }
                        }

                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentPadding = PaddingValues(vertical = Dimens.Space16),
                            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
                        ) {
                            if (state.finishedJobs.isNotEmpty()) {
                                item(key = "header_finished") {
                                    SectionHeader(title = stringResource(R.string.queue_section_finished))
                                }
                                items(state.finishedJobs, key = { "f_${it.job.jobId}" }) { item ->
                                    FinishedJobCard(
                                        item = item,
                                        onOpen = { onOpenViewer(item.job.sessionId) },
                                        onRetry = { viewModel.retryJob(item.job.jobId, lowerQuality = false) },
                                        onRetryLowerQuality = {
                                            viewModel.retryJob(item.job.jobId, lowerQuality = true)
                                        }
                                    )
                                }
                            } else {
                                item(key = "no_finished_placeholder") {
                                    EmptyState(
                                        iconRes = R.drawable.ic_sphere,
                                        title = stringResource(R.string.queue_empty_finished_title),
                                        body = stringResource(R.string.queue_empty_finished_body)
                                    )
                                }
                            }
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(Dimens.Space16),
                        verticalArrangement = Arrangement.spacedBy(Dimens.Space12),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (state.gateReason != GatePauseReason.NONE && state.queuedJobs.isNotEmpty()) {
                            item(key = "gate_waiting_banner") {
                                GateWaitingCard(
                                    reason = state.gateReason,
                                    onStartNowAnyway = viewModel::startNowAnyway,
                                    modifier = Modifier.widthIn(max = MaxQueueContentWidth)
                                )
                            }
                        }

                        val running = state.runningJob
                        if (running != null) {
                            item(key = "header_running") {
                                SectionHeader(
                                    title = stringResource(R.string.queue_section_running),
                                    modifier = Modifier.widthIn(max = MaxQueueContentWidth)
                                )
                            }
                            item(key = "running_${running.job.jobId}") {
                                RunningJobCard(
                                    item = running,
                                    onCancel = { viewModel.cancelJob(running.job.jobId) },
                                    modifier = Modifier.widthIn(max = MaxQueueContentWidth)
                                )
                            }
                        }

                        if (state.queuedJobs.isNotEmpty()) {
                            item(key = "header_queued") {
                                SectionHeader(
                                    title = stringResource(R.string.queue_section_queued),
                                    modifier = Modifier.widthIn(max = MaxQueueContentWidth)
                                )
                            }
                            items(state.queuedJobs, key = { "q_${it.job.jobId}" }) { item ->
                                QueuedJobCard(
                                    item = item,
                                    onRemove = { viewModel.removeJob(item.job.jobId) },
                                    modifier = Modifier.widthIn(max = MaxQueueContentWidth)
                                )
                            }
                        }

                        if (state.finishedJobs.isNotEmpty()) {
                            item(key = "header_finished") {
                                SectionHeader(
                                    title = stringResource(R.string.queue_section_finished),
                                    modifier = Modifier.widthIn(max = MaxQueueContentWidth)
                                )
                            }
                            items(state.finishedJobs, key = { "f_${it.job.jobId}" }) { item ->
                                FinishedJobCard(
                                    item = item,
                                    onOpen = { onOpenViewer(item.job.sessionId) },
                                    onRetry = { viewModel.retryJob(item.job.jobId, lowerQuality = false) },
                                    onRetryLowerQuality = {
                                        viewModel.retryJob(item.job.jobId, lowerQuality = true)
                                    },
                                    modifier = Modifier.widthIn(max = MaxQueueContentWidth)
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
private fun GateWaitingCard(
    reason: GatePauseReason,
    onStartNowAnyway: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val (titleRes, bodyRes) = when (reason) {
        GatePauseReason.CHARGING ->
            R.string.queue_waiting_charger_title to R.string.queue_waiting_charger_body
        GatePauseReason.THERMAL ->
            R.string.queue_waiting_cooling_title to R.string.queue_waiting_cooling_body
        GatePauseReason.LOW_BATTERY ->
            R.string.queue_waiting_low_battery_title to R.string.queue_waiting_low_battery_body
        GatePauseReason.NONE -> return
    }

    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(
            containerColor = colorScheme.secondaryContainer,
            contentColor = colorScheme.onSecondaryContainer
        ),
        border = BorderStroke(1.dp, colorScheme.outline),
        modifier = modifier
            .fillMaxWidth()
            .testTag("queue_gate_waiting_card")
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    modifier = Modifier.size(Dimens.IconSize)
                )
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleMedium
                )
            }
            Text(
                text = stringResource(bodyRes),
                style = MaterialTheme.typography.bodyMedium
            )
            if (reason == GatePauseReason.CHARGING) {
                Spacer(modifier = Modifier.height(Dimens.Space4))
                Button(
                    onClick = onStartNowAnyway,
                    modifier = Modifier
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag("queue_start_now_anyway_button")
                ) {
                    Text(text = stringResource(R.string.queue_action_start_now_anyway))
                }
            }
        }
    }
}

@Composable
private fun RunningJobCard(
    item: QueueJobItem,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val job = item.job
    val pct = (job.tenthsOfPercent / TENTHS_PER_PERCENT).coerceIn(0, 100)
    val progressText = if (item.totalItems > 0) {
        stringResource(R.string.queue_progress_items, item.currentItem, item.totalItems, pct)
    } else {
        stringResource(R.string.queue_progress_pct, pct)
    }

    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier
            .fillMaxWidth()
            .testTag("queue_running_card_${job.jobId}")
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space16),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space12),
                verticalAlignment = Alignment.CenterVertically
            ) {
                QueueThumb(path = item.thumbPath)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.stageLabel,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = stringResource(
                            R.string.queue_job_meta,
                            job.preset,
                            job.canvasWidth,
                            job.canvasWidth / 2
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (job.degradeLevel > 0) {
                        Text(
                            text = stringResource(R.string.queue_degrade_badge, job.degradeLevel),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                Text(
                    text = progressText,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            LinearProgressIndicator(
                progress = { (job.tenthsOfPercent / TENTHS_MAX).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                val eta = item.eta
                val etaText = when {
                    eta == null -> ""
                    eta.minutes > 0L -> stringResource(R.string.queue_eta_min_sec, eta.minutes, eta.seconds)
                    else -> stringResource(R.string.queue_eta_sec, eta.seconds)
                }
                Text(
                    text = etaText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag("queue_cancel_button_${job.jobId}")
                ) {
                    Text(text = stringResource(R.string.action_cancel))
                }
            }
        }
    }
}

@Composable
private fun QueuedJobCard(
    item: QueueJobItem,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    val job = item.job
    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier
            .fillMaxWidth()
            .testTag("queue_queued_card_${job.jobId}")
    ) {
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimens.Space12),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Dimens.Space12),
                verticalAlignment = Alignment.CenterVertically
            ) {
                QueueThumb(path = item.thumbPath)
                Column {
                    Text(
                        text = stringResource(R.string.status_queued),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = stringResource(
                            R.string.queue_job_meta,
                            job.preset,
                            job.canvasWidth,
                            job.canvasWidth / 2
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            TextButton(
                onClick = onRemove,
                modifier = Modifier
                    .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                    .testTag("queue_remove_button_${job.jobId}")
            ) {
                Text(text = stringResource(R.string.queue_action_remove))
            }
        }
    }
}

@Composable
private fun FinishedJobCard(
    item: QueueJobItem,
    onOpen: () -> Unit,
    onRetry: () -> Unit,
    onRetryLowerQuality: () -> Unit,
    modifier: Modifier = Modifier
) {
    val job = item.job
    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier
            .fillMaxWidth()
            .testTag("queue_finished_card_${job.jobId}")
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space12),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space12),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    QueueThumb(path = item.thumbPath)
                    Column {
                        Text(
                            text = when (job.state) {
                                JobState.DONE -> stringResource(R.string.queue_status_done)
                                JobState.FAILED -> stringResource(R.string.status_failed)
                                JobState.CANCELLED -> stringResource(R.string.queue_status_cancelled)
                                else -> job.state.name
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(
                                R.string.queue_job_meta,
                                job.preset,
                                job.canvasWidth,
                                job.canvasWidth / 2
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val report = item.report
                        if (job.state == JobState.DONE && report != null) {
                            Text(
                                text = stringResource(
                                    R.string.queue_report_summary,
                                    report.formattedElapsed(),
                                    report.formattedPeakRss(),
                                    report.degradeLevel
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (job.degradeLevel > 0) {
                            Text(
                                text = stringResource(R.string.queue_degrade_badge, job.degradeLevel),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }

                if (job.state == JobState.DONE) {
                    Button(
                        onClick = onOpen,
                        modifier = Modifier
                            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                            .testTag("queue_open_button_${job.jobId}")
                    ) {
                        Text(text = stringResource(R.string.queue_action_open))
                    }
                }
            }

            if (item.gpanoWarning && job.state == JobState.DONE) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_warning),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.export_warning_gpano_missing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            if (job.state == JobState.DONE && item.reportWarnings.isNotEmpty()) {
                item.reportWarnings.forEach { warning ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_warning),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = warning.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }

            if (job.state == JobState.FAILED) {
                val notice = item.errorNotice
                if (notice != null) {
                    Text(
                        text = notice.explanation,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    if (notice.suggestedAction.isNotBlank()) {
                        Text(
                            text = notice.suggestedAction,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    val errRes = item.errorStringRes ?: R.string.queue_error_internal
                    Text(
                        text = stringResource(errRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
                    verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
                ) {
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                            .testTag("queue_retry_button_${job.jobId}")
                    ) {
                        Text(text = stringResource(R.string.action_retry))
                    }
                    if (item.canLowerQualityRetry) {
                        Button(
                            onClick = onRetryLowerQuality,
                            modifier = Modifier
                                .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                                .testTag("queue_retry_lower_button_${job.jobId}")
                        ) {
                            Text(text = stringResource(R.string.queue_action_retry_lower))
                        }
                    }
                }
            } else if (job.state == JobState.CANCELLED) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                            .testTag("queue_retry_button_${job.jobId}")
                    ) {
                        Text(text = stringResource(R.string.action_retry))
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueThumb(path: String?) {
    val thumb = rememberSessionThumbnail(path)
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(Dimens.RadiusSmall),
        modifier = Modifier
            .width(QueueThumbWidth)
            .height(QueueThumbHeight)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
            if (thumb != null) {
                Image(
                    bitmap = thumb,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                SphereGlyph(modifier = Modifier.size(QueueThumbGlyphSize))
            }
        }
    }
}
