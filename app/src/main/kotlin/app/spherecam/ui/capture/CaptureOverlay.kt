package app.spherecam.ui.capture

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import app.spherecam.core.capture.CaptureHint
import app.spherecam.core.capture.CaptureTuning
import app.spherecam.core.capture.NodeMath
import app.spherecam.core.capture.NodeState
import app.spherecam.core.capture.OverlayProjection
import app.spherecam.core.grid.GridPlan
import app.spherecam.core.math.Angles
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import kotlin.math.abs
import kotlin.math.roundToInt

// Visual geometry and animation constants from Prompt 09 Section 5.6.
private val PENDING_RING_RADIUS = 9.dp
private val PENDING_RING_STROKE = 2.dp
private val CAPTURED_DOT_RADIUS = 6.dp
private val GUIDED_RING_RADIUS = 18.dp
private val GUIDED_RING_STROKE = 2.5.dp
private val RETICLE_RADIUS = 28.dp
private val RETICLE_DOT_RADIUS = 4.dp
private val RETICLE_STROKE = 2.dp
private val HOLD_ARC_STROKE = 4.dp
private val FOOTPRINT_STROKE = 1.5.dp
private val LEVEL_LINE_WIDTH = 160.dp
private val LEVEL_LINE_STROKE = 1.5.dp
private val EDGE_ARROW_MARGIN = 48.dp
private val EDGE_ARROW_HALF_SIZE = 10.dp
private val EDGE_LABEL_INSET = 24.dp

private const val PENDING_WHITE_ALPHA = 0.80f
private const val FOOTPRINT_FILL_ALPHA = 0.18f
private const val FOOTPRINT_STROKE_ALPHA = 0.60f
private const val LEVEL_LINE_ALPHA = 0.65f
private const val SHOT_FLASH_PEAK_ALPHA = 0.18f
private const val SHOT_FLASH_DURATION_MS = 120
private const val GUIDED_PULSE_MIN = 1.0f
private const val GUIDED_PULSE_MAX = 1.15f
private const val GUIDED_PULSE_PERIOD_MS = 900
private const val HOLD_ARC_START_ANGLE_DEG = -90f
private const val FULL_SWEEP_DEG = 360f
private const val MAX_DISPLAY_ANGLE_DEG = 180

/**
 * 60 Hz guided-capture overlay Canvas: renders footprints, planned node dots, pulsing guided
 * target, reticle + hold arc, off-screen edge arrow + degree readout, roll level line, and
 * shot flash without per-frame object allocations or composition-level hot state reads.
 */
@Composable
fun CaptureOverlay(
    hotFrameState: State<HotFrame>,
    plan: GridPlan?,
    startHeadingDeg: Double,
    portraitHFovDeg: Double,
    portraitVFovDeg: Double,
    flashTriggerCount: Int,
    reduceMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val primaryColor = colorScheme.primary
    val amberColor = colorScheme.secondary
    val errorColor = colorScheme.error
    val neutralWhite = Color.White

    val pulseScaleState = if (reduceMotion) {
        remember { androidx.compose.runtime.mutableFloatStateOf(GUIDED_PULSE_MIN) }
    } else {
        val infiniteTransition = rememberInfiniteTransition(label = "guided_pulse")
        infiniteTransition.animateFloat(
            initialValue = GUIDED_PULSE_MIN,
            targetValue = GUIDED_PULSE_MAX,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = GUIDED_PULSE_PERIOD_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "guided_pulse_scale"
        )
    }

    val flashAnimatable = remember { Animatable(0f) }
    LaunchedEffect(flashTriggerCount, reduceMotion) {
        if (reduceMotion) {
            flashAnimatable.snapTo(0f)
        } else if (flashTriggerCount > 0) {
            flashAnimatable.snapTo(SHOT_FLASH_PEAK_ALPHA)
            flashAnimatable.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = SHOT_FLASH_DURATION_MS, easing = LinearEasing)
            )
        }
    }
    val flashAlphaState = flashAnimatable.asState()

    val footprintPath = remember { Path() }
    val arrowPath = remember { Path() }
    val footprintCoords = remember { FloatArray(8) }
    val textMeasurer = rememberTextMeasurer()
    val distanceLabelStyle = MaterialTheme.typography.labelMedium.copy(color = amberColor)
    val distanceLabelCache = remember(distanceLabelStyle) { HashMap<Int, TextLayoutResult>(64) }

    val nodeDirs = remember(plan, startHeadingDeg) {
        if (plan == null) {
            emptyArray()
        } else {
            Array(plan.nodes.size) { idx ->
                NodeMath.nodeDirectionWorld(plan.nodes[idx], startHeadingDeg)
            }
        }
    }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        val hot = hotFrameState.value
        val snap = hot.capture
        val q = snap?.q ?: hot.q ?: Quat.IDENTITY
        val ui = snap?.ui
        val pulseScale = pulseScaleState.value
        val flashAlpha = flashAlphaState.value

        val tangents = OverlayProjection.visibleTangents(
            portraitHFovDeg = portraitHFovDeg,
            portraitVFovDeg = portraitVFovDeg,
            viewWidth = w,
            viewHeight = h
        )

        val centerX = w * 0.5f
        val centerY = h * 0.5f
        val center = Offset(centerX, centerY)

        // 1. Captured footprints (only when all 4 corners lie in front of the camera plane).
        if (snap != null) {
            val fillPaintColor = primaryColor.copy(alpha = FOOTPRINT_FILL_ALPHA)
            val strokePaintColor = primaryColor.copy(alpha = FOOTPRINT_STROKE_ALPHA)
            val fpStrokePx = FOOTPRINT_STROKE.toPx()

            for (fp in snap.footprints) {
                if (fp.corners.size != 4) continue
                var allInFront = true
                for (i in 0 until 4) {
                    val dDev = NodeMath.worldToDevice(q, fp.corners[i])
                    val pt = OverlayProjection.project(dDev, w, h, tangents.tanH, tangents.tanV)
                    if (!pt.inFront) {
                        allInFront = false
                        break
                    }
                    footprintCoords[i * 2] = pt.x
                    footprintCoords[i * 2 + 1] = pt.y
                }
                if (allInFront) {
                    footprintPath.reset()
                    footprintPath.moveTo(footprintCoords[0], footprintCoords[1])
                    footprintPath.lineTo(footprintCoords[2], footprintCoords[3])
                    footprintPath.lineTo(footprintCoords[4], footprintCoords[5])
                    footprintPath.lineTo(footprintCoords[6], footprintCoords[7])
                    footprintPath.close()
                    drawPath(path = footprintPath, color = fillPaintColor, style = Fill)
                    drawPath(
                        path = footprintPath,
                        color = strokePaintColor,
                        style = Stroke(width = fpStrokePx)
                    )
                }
            }
        }

        // 2. Node dots: pending, captured, guided pulsing target, and aligned candidate.
        val pendingRadiusPx = PENDING_RING_RADIUS.toPx()
        val pendingStrokePx = PENDING_RING_STROKE.toPx()
        val capturedRadiusPx = CAPTURED_DOT_RADIUS.toPx()
        val guidedBaseRadiusPx = GUIDED_RING_RADIUS.toPx()
        val guidedStrokePx = GUIDED_RING_STROKE.toPx()
        val pendingRingColor = neutralWhite.copy(alpha = PENDING_WHITE_ALPHA)

        var guidedDevDir: Vec3? = null
        var guidedScreenPtOnScreen = false

        if (ui != null && nodeDirs.isNotEmpty()) {
            val nodes = ui.nodes
            val guidedId = ui.guidedTargetId
            val candidateId = ui.candidateId

            for (i in nodes.indices) {
                val nodeUi = nodes[i]
                val worldDir = nodeDirs[i]
                val dDev = NodeMath.worldToDevice(q, worldDir)
                val pt = OverlayProjection.project(dDev, w, h, tangents.tanH, tangents.tanV)

                val isGuided = nodeUi.id == guidedId
                val isCandidate = nodeUi.id == candidateId

                if (isGuided) {
                    guidedDevDir = dDev
                    guidedScreenPtOnScreen = pt.inFront && pt.onScreen
                }

                if (!pt.inFront) continue
                val pos = Offset(pt.x, pt.y)

                when {
                    nodeUi.state == NodeState.CAPTURED -> {
                        drawCircle(
                            color = primaryColor,
                            radius = capturedRadiusPx,
                            center = pos
                        )
                    }

                    isGuided -> {
                        val ringColor = if (isCandidate) primaryColor else amberColor
                        val innerColor = if (isCandidate) primaryColor else amberColor
                        drawCircle(
                            color = ringColor,
                            radius = guidedBaseRadiusPx * pulseScale,
                            center = pos,
                            style = Stroke(width = guidedStrokePx)
                        )
                        drawCircle(
                            color = innerColor,
                            radius = capturedRadiusPx,
                            center = pos
                        )
                    }

                    isCandidate -> {
                        drawCircle(
                            color = primaryColor,
                            radius = pendingRadiusPx,
                            center = pos,
                            style = Stroke(width = pendingStrokePx)
                        )
                        drawCircle(
                            color = primaryColor,
                            radius = capturedRadiusPx * 0.65f,
                            center = pos
                        )
                    }

                    else -> {
                        drawCircle(
                            color = pendingRingColor,
                            radius = pendingRadiusPx,
                            center = pos,
                            style = Stroke(width = pendingStrokePx)
                        )
                    }
                }
            }
        }

        // 5. Level line rotated by -roll through the reticle center.
        val angles = if (ui != null) {
            null
        } else {
            Angles.fromQuaternion(q, null)
        }
        val rollDeg = ui?.rollDeg ?: angles?.rollDeg ?: 0.0
        val pitchDeg = ui?.pitchDeg ?: angles?.pitchDeg ?: 0.0
        val rollExceeded = abs(rollDeg) > CaptureTuning.MAX_ROLL_DEG &&
            abs(pitchDeg) <= CaptureTuning.ROLL_IGNORE_PITCH_THRESHOLD_DEG
        val levelColor = if (rollExceeded) amberColor else neutralWhite.copy(alpha = LEVEL_LINE_ALPHA)
        val halfLevelPx = LEVEL_LINE_WIDTH.toPx() * 0.5f

        withTransform({
            rotate(degrees = -rollDeg.toFloat(), pivot = center)
        }) {
            drawLine(
                color = levelColor,
                start = Offset(centerX - halfLevelPx, centerY),
                end = Offset(centerX + halfLevelPx, centerY),
                strokeWidth = LEVEL_LINE_STROKE.toPx(),
                cap = StrokeCap.Round
            )
        }

        // 3. Center reticle + hold progress arc.
        val reticleRadiusPx = RETICLE_RADIUS.toPx()
        val reticleStrokePx = RETICLE_STROKE.toPx()
        val reticleColor = when {
            ui == null -> neutralWhite
            ui.hint == CaptureHint.MOVE_SLOWER -> errorColor
            ui.candidateId != null -> primaryColor
            else -> neutralWhite
        }

        drawCircle(
            color = reticleColor,
            radius = reticleRadiusPx,
            center = center,
            style = Stroke(width = reticleStrokePx)
        )
        drawCircle(
            color = reticleColor,
            radius = RETICLE_DOT_RADIUS.toPx(),
            center = center
        )

        if (ui != null && ui.holdProgress > 0f) {
            val arcStrokePx = HOLD_ARC_STROKE.toPx()
            val arcDiameter = reticleRadiusPx * 2f
            drawArc(
                color = primaryColor,
                startAngle = HOLD_ARC_START_ANGLE_DEG,
                sweepAngle = FULL_SWEEP_DEG * ui.holdProgress.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(centerX - reticleRadiusPx, centerY - reticleRadiusPx),
                size = Size(arcDiameter, arcDiameter),
                style = Stroke(width = arcStrokePx, cap = StrokeCap.Round)
            )
        }

        // 4. Off-screen edge guidance arrow + angular distance readout for the guided target.
        val gDev = guidedDevDir
        val guidedIdx = ui?.guidedTargetId
        if (ui != null && gDev != null && guidedIdx != null && !guidedScreenPtOnScreen) {
            val marginPx = EDGE_ARROW_MARGIN.toPx()
            val edge = OverlayProjection.edgeGuidance(
                dDev = gDev,
                viewW = w,
                viewH = h,
                marginPx = marginPx
            )
            val arrowHalf = EDGE_ARROW_HALF_SIZE.toPx()
            arrowPath.reset()
            arrowPath.moveTo(arrowHalf * 1.25f, 0f)
            arrowPath.lineTo(-arrowHalf * 0.85f, -arrowHalf * 0.85f)
            arrowPath.lineTo(-arrowHalf * 0.45f, 0f)
            arrowPath.lineTo(-arrowHalf * 0.85f, arrowHalf * 0.85f)
            arrowPath.close()

            withTransform({
                translate(left = edge.x, top = edge.y)
                rotate(degrees = edge.angleDeg, pivot = Offset.Zero)
            }) {
                drawPath(path = arrowPath, color = amberColor, style = Fill)
            }

            val errRounded = ui.nodes.getOrNull(guidedIdx)
                ?.errorDeg
                ?.roundToInt()
                ?.coerceIn(0, MAX_DISPLAY_ANGLE_DEG)
                ?: 0
            val layout = distanceLabelCache.getOrPut(errRounded) {
                textMeasurer.measure(text = "$errRounded°", style = distanceLabelStyle)
            }

            // Place the degree label slightly inward from the edge arrow toward center so it never clips.
            val toCenterX = centerX - edge.x
            val toCenterY = centerY - edge.y
            val norm = kotlin.math.hypot(toCenterX, toCenterY).coerceAtLeast(1f)
            val labelInset = EDGE_LABEL_INSET.toPx()
            val anchorX = edge.x + (toCenterX / norm) * labelInset
            val anchorY = edge.y + (toCenterY / norm) * labelInset
            val textW = layout.size.width.toFloat()
            val textH = layout.size.height.toFloat()
            drawText(
                textLayoutResult = layout,
                topLeft = Offset(
                    x = (anchorX - textW * 0.5f).coerceIn(0f, (w - textW).coerceAtLeast(0f)),
                    y = (anchorY - textH * 0.5f).coerceIn(0f, (h - textH).coerceAtLeast(0f))
                )
            )
        }

        // 6. Shot confirmation flash.
        if (flashAlpha > 0f) {
            drawRect(color = neutralWhite.copy(alpha = flashAlpha))
        }
    }
}
