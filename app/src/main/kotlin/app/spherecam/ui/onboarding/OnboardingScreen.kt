package app.spherecam.ui.onboarding

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spherecam.R
import app.spherecam.ui.capture.rememberReduceMotion
import app.spherecam.ui.theme.Dimens
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

private const val ONBOARDING_PAGE_COUNT = 4
private const val DOT_GRID_ANIM_PERIOD_MS = 3200
private val MaxOnboardingWidth = 560.dp

private data class OnboardingPageSpec(
    @StringRes val titleRes: Int,
    @StringRes val bodyRes: Int,
    @DrawableRes val iconRes: Int,
    val showDotGridAnimation: Boolean = false
)

private val onboardingPages = listOf(
    OnboardingPageSpec(
        titleRes = R.string.onboarding_page_1_title,
        bodyRes = R.string.onboarding_page_1_body,
        iconRes = R.drawable.ic_sphere
    ),
    OnboardingPageSpec(
        titleRes = R.string.onboarding_page_2_title,
        bodyRes = R.string.onboarding_page_2_body,
        iconRes = R.drawable.ic_camera,
        showDotGridAnimation = true
    ),
    OnboardingPageSpec(
        titleRes = R.string.onboarding_page_3_title,
        bodyRes = R.string.onboarding_page_3_body,
        iconRes = R.drawable.ic_queue
    ),
    OnboardingPageSpec(
        titleRes = R.string.onboarding_page_4_title,
        bodyRes = R.string.onboarding_page_4_body,
        iconRes = R.drawable.ic_info
    )
)

@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pagerState = rememberPagerState(pageCount = { ONBOARDING_PAGE_COUNT })
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val isLastPage = pagerState.currentPage == ONBOARDING_PAGE_COUNT - 1

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = Dimens.Space24, vertical = Dimens.Space16),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = MaxOnboardingWidth),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = { viewModel.completeOnboarding(onFinished) },
                    enabled = !isSaving,
                    modifier = Modifier
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag("button_onboarding_skip")
                ) {
                    Text(text = stringResource(R.string.onboarding_skip))
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .widthIn(max = MaxOnboardingWidth)
            ) { pageIndex ->
                val page = onboardingPages[pageIndex]
                OnboardingPageContent(page = page)
            }

            PagerIndicator(
                pageCount = ONBOARDING_PAGE_COUNT,
                currentPage = pagerState.currentPage,
                modifier = Modifier.padding(vertical = Dimens.Space16)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = MaxOnboardingWidth)
                    .padding(bottom = Dimens.Space8),
                horizontalArrangement = Arrangement.End
            ) {
                Button(
                    onClick = {
                        if (isLastPage) {
                            viewModel.completeOnboarding(onFinished)
                        } else {
                            scope.launch {
                                pagerState.animateScrollToPage(pagerState.currentPage + 1)
                            }
                        }
                    },
                    enabled = !isSaving,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = Dimens.MinTouchTarget)
                        .testTag(
                            if (isLastPage) "button_onboarding_get_started" else "button_onboarding_next"
                        )
                ) {
                    Text(
                        text = stringResource(
                            if (isLastPage) R.string.onboarding_get_started else R.string.onboarding_next
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun OnboardingPageContent(page: OnboardingPageSpec) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = Dimens.Space16),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (page.showDotGridAnimation) {
            DotGridCapturePreview(
                modifier = Modifier
                    .size(216.dp)
                    .padding(Dimens.Space8)
            )
        } else {
            Surface(
                shape = RoundedCornerShape(Dimens.RadiusLarge),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                modifier = Modifier.size(168.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(page.iconRes),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(72.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(Dimens.Space32))

        Text(
            text = stringResource(page.titleRes),
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onBackground
        )

        Spacer(modifier = Modifier.height(Dimens.Space12))

        Text(
            text = stringResource(page.bodyRes),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(max = 420.dp)
        )
    }
}

@Composable
private fun DotGridCapturePreview(modifier: Modifier = Modifier) {
    val reduceMotion = rememberReduceMotion()
    val phase = if (reduceMotion) {
        0.55f
    } else {
        val transition = rememberInfiniteTransition(label = "onboarding_dot_grid")
        val animated by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = DOT_GRID_ANIM_PERIOD_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "capture_cycle"
        )
        animated
    }
    val dotGridDescription = stringResource(R.string.cd_onboarding_dot_grid)
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val muted = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val surface = MaterialTheme.colorScheme.surface

    Surface(
        shape = RoundedCornerShape(Dimens.RadiusLarge),
        color = surface,
        tonalElevation = 2.dp,
        modifier = modifier.semantics { contentDescription = dotGridDescription }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cols = 5
            val rows = 3
            val marginX = size.width * 0.18f
            val marginY = size.height * 0.24f
            val stepX = (size.width - 2f * marginX) / (cols - 1)
            val stepY = (size.height - 2f * marginY) / (rows - 1)

            // Active target is the center node (col = 2, row = 1).
            val targetCenter = Offset(marginX + 2 * stepX, marginY + stepY)

            // Reticle sweeps smoothly from left onto the target dot, holds, then flashes capture.
            val settleProgress = (phase / 0.55f).coerceIn(0f, 1f)
            val eased = 1f - (1f - settleProgress) * (1f - settleProgress)
            val reticleCenter = Offset(
                x = targetCenter.x - stepX * 1.15f * (1f - eased),
                y = targetCenter.y + sin(phase * 2f * PI.toFloat()) * (stepY * 0.14f) * (1f - eased)
            )
            val isAligned = settleProgress >= 0.95f
            val ringPulse = if (isAligned) ((phase - 0.55f) / 0.45f).coerceIn(0f, 1f) else 0f

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val center = Offset(marginX + c * stepX, marginY + r * stepY)
                    val isCapturedAlready = r == 1 && c < 2
                    val isCurrentTarget = r == 1 && c == 2
                    val dotColor: Color = when {
                        isCapturedAlready -> secondary
                        isCurrentTarget -> if (isAligned && ringPulse > 0.35f) secondary else primary
                        else -> muted
                    }
                    val radius = when {
                        isCurrentTarget -> size.minDimension * 0.055f
                        isCapturedAlready -> size.minDimension * 0.038f
                        else -> size.minDimension * 0.030f
                    }
                    drawCircle(color = dotColor, radius = radius, center = center)
                }
            }

            if (isAligned) {
                drawCircle(
                    color = secondary.copy(alpha = (1f - ringPulse) * 0.85f),
                    radius = size.minDimension * (0.08f + ringPulse * 0.10f),
                    center = targetCenter,
                    style = Stroke(width = 3.dp.toPx())
                )
            }

            // Reticle crosshair
            val reticleRadius = size.minDimension * 0.105f
            val arm = reticleRadius * 0.45f
            val strokePx = 2.dp.toPx()
            val reticleColor = if (isAligned) secondary else primary
            drawCircle(
                color = reticleColor,
                radius = reticleRadius,
                center = reticleCenter,
                style = Stroke(width = strokePx)
            )
            drawLine(
                color = reticleColor,
                start = Offset(reticleCenter.x - reticleRadius - arm, reticleCenter.y),
                end = Offset(reticleCenter.x - reticleRadius + arm * 0.3f, reticleCenter.y),
                strokeWidth = strokePx
            )
            drawLine(
                color = reticleColor,
                start = Offset(reticleCenter.x + reticleRadius - arm * 0.3f, reticleCenter.y),
                end = Offset(reticleCenter.x + reticleRadius + arm, reticleCenter.y),
                strokeWidth = strokePx
            )
        }
    }
}

@Composable
private fun PagerIndicator(
    pageCount: Int,
    currentPage: Int,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Dimens.Space8),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(pageCount) { index ->
            val selected = index == currentPage
            Box(
                modifier = Modifier
                    .height(8.dp)
                    .width(if (selected) 24.dp else 8.dp)
                    .clip(CircleShape)
                    .background(
                        if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                        }
                    )
            )
        }
    }
}
