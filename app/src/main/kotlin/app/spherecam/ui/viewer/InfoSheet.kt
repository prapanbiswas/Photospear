package app.spherecam.ui.viewer

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import app.spherecam.R
import app.spherecam.core.stitch.StitchReport
import app.spherecam.core.stitch.StitchWarningNotice
import app.spherecam.core.viewer.GpanoMetadata
import app.spherecam.ui.theme.Dimens
import app.spherecam.ui.theme.SphereCamTheme
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InfoSheet(
    imageWidth: Int,
    imageHeight: Int,
    fileSizeBytes: Long,
    createdAtEpochMs: Long?,
    gpano: GpanoMetadata?,
    presetName: String? = null,
    stitchReport: StitchReport? = null,
    reportWarnings: List<StitchWarningNotice> = emptyList(),
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        InfoSheetContent(
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            fileSizeBytes = fileSizeBytes,
            createdAtEpochMs = createdAtEpochMs,
            gpano = gpano,
            presetName = presetName,
            stitchReport = stitchReport,
            reportWarnings = reportWarnings
        )
    }
}

@Composable
private fun InfoSheetContent(
    imageWidth: Int,
    imageHeight: Int,
    fileSizeBytes: Long,
    createdAtEpochMs: Long?,
    gpano: GpanoMetadata?,
    presetName: String? = null,
    stitchReport: StitchReport? = null,
    reportWarnings: List<StitchWarningNotice> = emptyList()
) {
    val context = LocalContext.current
    val formattedDate = remember(createdAtEpochMs) {
        createdAtEpochMs?.let {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
        }
    }
    val formattedSize = remember(context, fileSizeBytes) {
        Formatter.formatShortFileSize(context, fileSizeBytes.coerceAtLeast(0L))
    }

    val gpanoText = if (gpano == null || !gpano.hasAnyTag()) {
        stringResource(R.string.viewer_info_gpano_none)
    } else {
        val proj = gpano.projectionType ?: stringResource(R.string.viewer_info_gpano_proj_default)
        val fullW = gpano.fullPanoWidthPixels ?: imageWidth
        val fullH = gpano.fullPanoHeightPixels ?: imageHeight
        val cropW = gpano.croppedAreaImageWidthPixels ?: imageWidth
        val cropH = gpano.croppedAreaImageHeightPixels ?: imageHeight
        val left = gpano.croppedAreaLeftPixels ?: 0
        val top = gpano.croppedAreaTopPixels ?: 0
        val summary = stringResource(
            R.string.viewer_info_gpano_summary,
            proj,
            fullW,
            fullH,
            cropW,
            cropH,
            left,
            top
        )
        val initHeading = gpano.initialViewHeadingDegrees
        if (initHeading != null) {
            val headingPart = stringResource(R.string.viewer_info_gpano_heading, initHeading)
            stringResource(R.string.viewer_info_gpano_with_heading, summary, headingPart)
        } else {
            summary
        }
    }

    val presetDisplay = when (presetName?.uppercase()) {
        "STANDARD" -> stringResource(R.string.preset_standard_title)
        "BALANCED" -> stringResource(R.string.preset_balanced_title)
        "HIGH" -> stringResource(R.string.preset_high_title)
        "STUDIO" -> stringResource(R.string.preset_studio_title)
        null, "" -> stringResource(R.string.viewer_info_preset_default)
        else -> presetName
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Dimens.Space24, vertical = Dimens.Space16),
        verticalArrangement = Arrangement.spacedBy(Dimens.Space12)
    ) {
        Text(
            text = stringResource(R.string.viewer_info_title),
            style = MaterialTheme.typography.titleLarge
        )
        HorizontalDivider()
        InfoRow(
            label = stringResource(R.string.viewer_info_dimensions),
            value = stringResource(R.string.viewer_info_dimensions_value, imageWidth, imageHeight)
        )
        InfoRow(
            label = stringResource(R.string.viewer_info_preset),
            value = presetDisplay
        )
        InfoRow(
            label = stringResource(R.string.viewer_info_file_size),
            value = formattedSize
        )
        InfoRow(
            label = stringResource(R.string.viewer_info_date),
            value = formattedDate ?: stringResource(R.string.viewer_info_date_unknown)
        )
        InfoRow(
            label = stringResource(R.string.viewer_info_gpano),
            value = gpanoText
        )
        if (stitchReport != null) {
            HorizontalDivider()
            InfoRow(
                label = stringResource(R.string.viewer_info_stitch_time),
                value = stitchReport.formattedElapsed()
            )
            InfoRow(
                label = stringResource(R.string.viewer_info_peak_rss),
                value = stitchReport.formattedPeakRss()
            )
            if (stitchReport.frameCount > 0) {
                InfoRow(
                    label = stringResource(R.string.viewer_info_matches),
                    value = stringResource(
                        R.string.viewer_info_matches_value,
                        stitchReport.inlierCount,
                        stitchReport.usedFrameCount,
                        stitchReport.frameCount
                    )
                )
            }
            InfoRow(
                label = stringResource(R.string.viewer_info_tier),
                value = stringResource(R.string.viewer_info_tier_value, stitchReport.degradeLevel)
            )
        }
        if (reportWarnings.isNotEmpty()) {
            HorizontalDivider()
            Text(
                text = stringResource(R.string.viewer_info_warnings),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            reportWarnings.forEach { warning ->
                Text(
                    text = warning.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = Dimens.Space16)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun InfoSheetPreview() {
    SphereCamTheme(darkTheme = true) {
        Surface {
            InfoSheetContent(
                imageWidth = 8192,
                imageHeight = 4096,
                fileSizeBytes = 6_420_000L,
                createdAtEpochMs = 1_764_000_000_000L,
                gpano = GpanoMetadata(
                    projectionType = "equirectangular",
                    fullPanoWidthPixels = 8192,
                    fullPanoHeightPixels = 4096,
                    croppedAreaImageWidthPixels = 8192,
                    croppedAreaImageHeightPixels = 4096,
                    croppedAreaLeftPixels = 0,
                    croppedAreaTopPixels = 0,
                    initialViewHeadingDegrees = 45f
                )
            )
        }
    }
}
