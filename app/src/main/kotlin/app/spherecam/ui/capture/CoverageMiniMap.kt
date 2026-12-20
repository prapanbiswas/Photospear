package app.spherecam.ui.capture

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.spherecam.R
import app.spherecam.core.capture.MiniMapMath
import app.spherecam.core.capture.NodeState
import app.spherecam.core.grid.CoverageHole
import app.spherecam.core.grid.GridPlan
import app.spherecam.ui.theme.Dimens

// Mini-map fixed viewport dimensions and marker radii per Prompt 09 Section 5.7.
private val MINI_MAP_WIDTH = 120.dp
private val MINI_MAP_HEIGHT = 60.dp
private val PENDING_RADIUS = 2.5.dp
private val CAPTURED_RADIUS = 2.8.dp
private val GUIDED_RADIUS = 3.5.dp
private val HOLE_RADIUS = 5.dp
private val MARKER_STROKE = 1.2.dp
private val CROSS_HALF_ARM = 4.dp

private const val CONTAINER_ALPHA = 0.78f
private const val HORIZON_GUIDE_ALPHA = 0.25f
private const val PENDING_ALPHA = 0.70f

/**
 * 120x60 dp equirectangular sphere coverage mini-map showing pending, captured, and guided nodes,
 * live view crosshair, and uncovered coverage holes during finish review.
 */
@Composable
fun CoverageMiniMap(
    hotFrameState: State<HotFrame>,
    plan: GridPlan?,
    startHeadingDeg: Double,
    holes: List<CoverageHole>,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val containerColor = colorScheme.surface.copy(alpha = CONTAINER_ALPHA)
    val borderColor = colorScheme.outline
    val horizonColor = colorScheme.onSurfaceVariant.copy(alpha = HORIZON_GUIDE_ALPHA)
    val pendingColor = Color.White.copy(alpha = PENDING_ALPHA)
    val capturedColor = colorScheme.primary
    val guidedColor = colorScheme.secondary
    val holeColor = colorScheme.error
    val markerColor = colorScheme.onSurface
    val cdText = stringResource(R.string.capture_cd_minimap)

    Canvas(
        modifier = modifier
            .size(width = MINI_MAP_WIDTH, height = MINI_MAP_HEIGHT)
            .clip(RoundedCornerShape(Dimens.RadiusSmall))
            .semantics { contentDescription = cdText }
    ) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        drawRect(color = containerColor)
        drawRect(color = borderColor, style = Stroke(width = 1.dp.toPx()))
        drawLine(
            color = horizonColor,
            start = Offset(0f, h * 0.5f),
            end = Offset(w, h * 0.5f),
            strokeWidth = 1.dp.toPx()
        )

        val ui = hotFrameState.value.capture?.ui
        val markerStrokePx = MARKER_STROKE.toPx()

        if (plan != null) {
            val nodes = plan.nodes
            val uiNodes = ui?.nodes
            val guidedId = ui?.guidedTargetId

            for (i in nodes.indices) {
                val node = nodes[i]
                val pt = MiniMapMath.miniMapPoint(
                    yawRelDeg = node.yawDeg,
                    pitchDeg = node.pitchDeg,
                    width = w,
                    height = h
                )
                val state = uiNodes?.getOrNull(i)?.state ?: NodeState.PENDING
                val isGuided = node.id == guidedId

                when {
                    state == NodeState.CAPTURED -> {
                        drawCircle(
                            color = capturedColor,
                            radius = CAPTURED_RADIUS.toPx(),
                            center = Offset(pt.x, pt.y)
                        )
                    }

                    isGuided -> {
                        drawCircle(
                            color = guidedColor,
                            radius = GUIDED_RADIUS.toPx(),
                            center = Offset(pt.x, pt.y)
                        )
                    }

                    else -> {
                        drawCircle(
                            color = pendingColor,
                            radius = PENDING_RADIUS.toPx(),
                            center = Offset(pt.x, pt.y),
                            style = Stroke(width = markerStrokePx)
                        )
                    }
                }
            }
        }

        // Uncovered coverage holes highlighted during finish review.
        for (hole in holes) {
            val holePt = MiniMapMath.miniMapPoint(
                yawRelDeg = hole.yawDeg - startHeadingDeg,
                pitchDeg = hole.pitchDeg,
                width = w,
                height = h
            )
            drawCircle(
                color = holeColor,
                radius = HOLE_RADIUS.toPx(),
                center = Offset(holePt.x, holePt.y),
                style = Stroke(width = markerStrokePx * 1.4f)
            )
        }

        // Live view marker cross at current heading relative to startHeadingDeg.
        val heading = ui?.headingDeg
        if (heading != null) {
            val viewPt = MiniMapMath.miniMapPoint(
                yawRelDeg = heading - startHeadingDeg,
                pitchDeg = ui.pitchDeg,
                width = w,
                height = h
            )
            val arm = CROSS_HALF_ARM.toPx()
            drawLine(
                color = markerColor,
                start = Offset(viewPt.x - arm, viewPt.y),
                end = Offset(viewPt.x + arm, viewPt.y),
                strokeWidth = markerStrokePx
            )
            drawLine(
                color = markerColor,
                start = Offset(viewPt.x, viewPt.y - arm),
                end = Offset(viewPt.x, viewPt.y + arm),
                strokeWidth = markerStrokePx
            )
        }
    }
}
