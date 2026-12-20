package app.spherecam.ui.gallery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.spherecam.FeatureFlags
import app.spherecam.R
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionSummary
import app.spherecam.data.rememberSessionThumbnail
import app.spherecam.ui.components.SphereGlyph
import app.spherecam.ui.components.StatusChip
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 2:1 equirectangular preview aspect ratio for sphere thumbnails.
private const val SPHERE_THUMB_ASPECT_RATIO = 2f / 1f
private const val TENTHS_PER_PERCENT = 10
private val CardGlyphSize = 52.dp
private val SelectionBadgeSize = 24.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SessionCard(
    summary: SessionSummary,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    isSelectionMode: Boolean = false,
    onStitchNow: (() -> Unit)? = null,
    onRestitch: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val dateLabel = remember(summary.createdAtEpochMs) {
        SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(summary.createdAtEpochMs))
    }
    val statusText = when (summary.status) {
        SessionStatus.DONE -> stringResource(R.string.status_done)
        SessionStatus.STITCHING -> stringResource(
            R.string.status_stitching_pct,
            (summary.progressTenths / TENTHS_PER_PERCENT).coerceIn(0, 100)
        )
        SessionStatus.QUEUED -> stringResource(R.string.status_queued)
        SessionStatus.CAPTURED -> stringResource(R.string.status_raw)
        SessionStatus.CAPTURING -> stringResource(R.string.status_capturing)
        SessionStatus.FAILED -> stringResource(R.string.status_failed)
        SessionStatus.CANCELLED -> stringResource(R.string.status_cancelled)
    }

    val outW = summary.outputWidth
    val outH = summary.outputHeight
    val cardCd = if (
        summary.status == SessionStatus.DONE &&
        outW != null &&
        outH != null
    ) {
        stringResource(
            R.string.cd_session_card_done,
            dateLabel,
            statusText,
            outW,
            outH
        )
    } else {
        stringResource(R.string.cd_session_card_status, dateLabel, statusText)
    }

    val border = if (isSelected) {
        BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
    } else {
        null
    }

    val thumbBitmap = rememberSessionThumbnail(summary.thumbPath)
    val selectionStateText = stringResource(
        if (isSelected) R.string.cd_session_selected else R.string.cd_session_not_selected
    )

    Card(
        shape = RoundedCornerShape(Dimens.RadiusMedium),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        border = border,
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = cardCd
                if (isSelectionMode || isSelected) {
                    selected = isSelected
                    stateDescription = selectionStateText
                }
            }
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
    ) {
        Column(
            modifier = Modifier.padding(Dimens.Space12),
            verticalArrangement = Arrangement.spacedBy(Dimens.Space8)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(Dimens.RadiusSmall),
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(SPHERE_THUMB_ASPECT_RATIO)
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (thumbBitmap != null) {
                        Image(
                            bitmap = thumbBitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        SphereGlyph(
                            modifier = Modifier
                                .size(CardGlyphSize)
                                .align(Alignment.Center)
                        )
                    }
                    if (isSelected) {
                        Surface(
                            color = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            shape = CircleShape,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(Dimens.Space8)
                                .size(SelectionBadgeSize)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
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

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space4)
            ) {
                Text(
                    text = pluralStringResource(
                        R.plurals.frames_count,
                        summary.frameCount,
                        summary.frameCount
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (summary.status == SessionStatus.DONE &&
                    outW != null &&
                    outH != null
                ) {
                    Text(
                        text = stringResource(
                            R.string.gallery_output_dimensions,
                            outW,
                            outH
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (FeatureFlags.STITCHING &&
                (summary.status == SessionStatus.CAPTURED ||
                    summary.status == SessionStatus.FAILED ||
                    summary.status == SessionStatus.CANCELLED) &&
                onStitchNow != null
            ) {
                FilledTonalButton(
                    onClick = onStitchNow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag("session_card_stitch_now_${summary.sessionId}")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_queue),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(Dimens.Space8))
                    Text(text = stringResource(R.string.gallery_stitch_now))
                }
            } else if (FeatureFlags.STITCHING &&
                summary.status == SessionStatus.DONE &&
                onRestitch != null
            ) {
                OutlinedButton(
                    onClick = onRestitch,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag("session_card_restitch_${summary.sessionId}")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_reset),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(Dimens.Space8))
                    Text(text = stringResource(R.string.gallery_restitch))
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SessionCardLightPreview() {
    SphereCamTheme(darkTheme = false) {
        Surface {
            SessionCard(
                summary = SessionSummary(
                    sessionId = "s1",
                    createdAtEpochMs = 1_764_000_000_000L,
                    status = SessionStatus.DONE,
                    frameCount = 26,
                    plannedFrameCount = 26,
                    outputWidth = 8192,
                    outputHeight = 4096,
                    thumbPath = null,
                    viewerProxyPath = null
                ),
                isSelected = false,
                onClick = {},
                onLongClick = {},
                modifier = Modifier.padding(Dimens.Space12)
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SessionCardDarkPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            SessionCard(
                summary = SessionSummary(
                    sessionId = "s2",
                    createdAtEpochMs = 1_764_000_000_000L,
                    status = SessionStatus.STITCHING,
                    frameCount = 26,
                    plannedFrameCount = 26,
                    outputWidth = null,
                    outputHeight = null,
                    thumbPath = null,
                    viewerProxyPath = null,
                    progressTenths = 640
                ),
                isSelected = true,
                onClick = {},
                onLongClick = {},
                modifier = Modifier.padding(Dimens.Space12)
            )
        }
    }
}
