package app.spherecam.viewer

import android.content.Context
import android.os.Build
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.WindowManager
import app.spherecam.core.math.Quat
import app.spherecam.core.viewer.CropResolution
import app.spherecam.core.viewer.ProjectionMode
import app.spherecam.core.viewer.VIEWER_DEFAULT_FOV_Y_DEG
import app.spherecam.core.viewer.VIEWER_DEFAULT_PITCH_DEG
import app.spherecam.core.viewer.VIEWER_DEFAULT_ROLL_DEG
import app.spherecam.core.viewer.VIEWER_DEFAULT_YAW_DEG
import app.spherecam.core.viewer.VIEWER_MIN_PITCH_DEG
import app.spherecam.core.viewer.ViewState
import app.spherecam.core.viewer.ViewerMath
import app.spherecam.sensors.OrientationSample
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

// Exponential decay friction (3.5 /s) and stop threshold (< 1 deg/s) from step 3 contract.
private const val FLING_FRICTION_PER_SEC = 3.5f
private const val FLING_STOP_SPEED_DEG_PER_SEC = 1.0f
private const val DOUBLE_TAP_ANIM_DURATION_MS = 250f
private const val RESET_ANIM_DURATION_MS = 250f
private const val PROJECTION_ANIM_DURATION_MS = 300f
private const val NS_TO_SEC = 1e-9f
private const val NS_TO_MS = 1e-6f
private const val MAX_FRAME_DT_SEC = 0.05f

// Quaternion SLERP smoothing weight per sample at SENSOR_DELAY_GAME (~0.35).
private const val GYRO_SLERP_ALPHA = 0.35f

class RenderSnapshot(
    val viewMatrix: FloatArray,
    val fovYDeg: Float,
    val projection: ProjectionMode,
    val cropOriginU: Float,
    val cropOriginV: Float,
    val cropScaleU: Float,
    val cropScaleV: Float
)

class ViewerController(
    private val context: Context,
    private val onSingleTap: () -> Unit,
    private val onUserInteraction: () -> Unit,
    private val onRequestRender: (RenderSnapshot) -> Unit
) {

    private val _viewState = MutableStateFlow(ViewState())
    val viewState: StateFlow<ViewState> = _viewState.asStateFlow()

    private val _isGyroEnabled = MutableStateFlow(false)
    val isGyroEnabled: StateFlow<Boolean> = _isGyroEnabled.asStateFlow()

    private val _renderSnapshot = MutableStateFlow(buildTouchSnapshot(ViewState()))
    val renderSnapshot: StateFlow<RenderSnapshot> = _renderSnapshot.asStateFlow()

    private var viewHeightPx = 1
    private var initialYawDeg = VIEWER_DEFAULT_YAW_DEG
    private var initialPitchDeg = VIEWER_DEFAULT_PITCH_DEG
    private var hasAppliedInitialHeading = false

    private var cropOriginU = 0f
    private var cropOriginV = 0f
    private var cropScaleU = 1f
    private var cropScaleV = 1f

    // Gyro state (only active while isGyroEnabled == true).
    private var smoothedQuat: Quat? = null
    private var latestGyroMatrix: FloatArray? = null
    private var gyroYawOffsetDeg = 0f
    private var needsInitialGyroAlign = false

    // Active fling state (deg/s).
    private var isFlinging = false
    private var flingVelYawDegPerSec = 0f
    private var flingVelPitchDegPerSec = 0f
    private var lastFrameTimeNs = 0L

    // Active transition animation (double-tap, reset, projection switch).
    private var isAnimating = false
    private var animStartTimeNs = 0L
    private var animDurationMs = DOUBLE_TAP_ANIM_DURATION_MS
    private var animStartState = ViewState()
    private var animEndState = ViewState()

    private val choreographer = Choreographer.getInstance()
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            onAnimationFrame(frameTimeNanos)
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                onUserInteraction()
                stopMotion()
                val next = ViewerMath.applyPinch(_viewState.value, detector.scaleFactor)
                updateTouchOrGyroViewState(next)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                stopMotion()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap()
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (scaleDetector.isInProgress) return false
                onUserInteraction()
                if (_isGyroEnabled.value) {
                    // Gyro ON: horizontal drag shifts yaw offset; vertical drag is ignored.
                    val dpp = ViewerMath.degPerPixel(_viewState.value.fovYDeg, viewHeightPx)
                    if (dpp > 0f) {
                        val dx = -distanceX
                        gyroYawOffsetDeg = ViewerMath.normalizeYaw(gyroYawOffsetDeg - dx * dpp)
                        latestGyroMatrix?.let { applyGyroMatrix(it) }
                    }
                    return true
                }
                val next = ViewerMath.applyDrag(
                    state = _viewState.value,
                    dxPx = -distanceX,
                    dyPx = -distanceY,
                    viewHeightPx = viewHeightPx
                )
                updateTouchOrGyroViewState(next)
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (scaleDetector.isInProgress || _isGyroEnabled.value) return false
                val dpp = ViewerMath.degPerPixel(_viewState.value.fovYDeg, viewHeightPx)
                if (dpp <= 0f) return false
                flingVelYawDegPerSec = -velocityX * dpp
                flingVelPitchDegPerSec = velocityY * dpp
                if (hypot(flingVelYawDegPerSec, flingVelPitchDegPerSec) < FLING_STOP_SPEED_DEG_PER_SEC) {
                    return false
                }
                isAnimating = false
                isFlinging = true
                lastFrameTimeNs = 0L
                choreographer.removeFrameCallback(frameCallback)
                choreographer.postFrameCallback(frameCallback)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                onUserInteraction()
                val current = _viewState.value
                val targetFov = ViewerMath.doubleTapTargetFov(current.fovYDeg, current.projection)
                startTransition(
                    target = current.copy(fovYDeg = targetFov),
                    durationMs = DOUBLE_TAP_ANIM_DURATION_MS
                )
                return true
            }
        }
    )

    fun setViewportHeight(heightPx: Int) {
        if (heightPx > 0) {
            viewHeightPx = heightPx
        }
    }

    fun applyCropResolution(crop: CropResolution.Supported) {
        cropOriginU = crop.originU
        cropOriginV = crop.originV
        cropScaleU = crop.scaleU
        cropScaleV = crop.scaleV
        initialYawDeg = crop.initialYawDeg
        initialPitchDeg = crop.initialPitchDeg

        if (!hasAppliedInitialHeading) {
            hasAppliedInitialHeading = true
            val current = _viewState.value
            val startPitch = if (current.projection == ProjectionMode.LITTLE_PLANET) {
                VIEWER_MIN_PITCH_DEG
            } else {
                initialPitchDeg
            }
            val updated = current.copy(yawDeg = initialYawDeg, pitchDeg = startPitch)
            updateTouchOrGyroViewState(updated, forceRender = true)
        } else {
            refreshSnapshot(forceRender = true)
        }
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        val scaleHandled = scaleDetector.onTouchEvent(event)
        val gestureHandled = gestureDetector.onTouchEvent(event)
        return scaleHandled || gestureHandled
    }

    fun setProjection(mode: ProjectionMode) {
        onUserInteraction()
        val current = _viewState.value
        if (current.projection == mode) return

        // Little Planet looks straight down (-89.9 deg) with N up; disable gyro if entering Little Planet.
        if (mode == ProjectionMode.LITTLE_PLANET && _isGyroEnabled.value) {
            _isGyroEnabled.value = false
            smoothedQuat = null
        }

        val targetPitch = when {
            mode == ProjectionMode.LITTLE_PLANET -> VIEWER_MIN_PITCH_DEG
            current.projection == ProjectionMode.LITTLE_PLANET -> initialPitchDeg
            else -> current.pitchDeg
        }
        val targetFov = ViewerMath.defaultFovFor(mode)
        startTransition(
            target = current.copy(
                pitchDeg = targetPitch,
                fovYDeg = targetFov,
                projection = mode
            ),
            durationMs = PROJECTION_ANIM_DURATION_MS
        )
    }

    fun setGyroEnabled(enabled: Boolean) {
        onUserInteraction()
        if (_isGyroEnabled.value == enabled) return
        stopMotion()
        _isGyroEnabled.value = enabled
        if (enabled) {
            if (_viewState.value.projection == ProjectionMode.LITTLE_PLANET) {
                val restored = _viewState.value.copy(
                    pitchDeg = initialPitchDeg,
                    fovYDeg = ViewerMath.defaultFovFor(ProjectionMode.NORMAL),
                    projection = ProjectionMode.NORMAL
                )
                _viewState.value = restored
            }
            smoothedQuat = null
            latestGyroMatrix = null
            needsInitialGyroAlign = true
        } else {
            smoothedQuat = null
            latestGyroMatrix = null
            refreshSnapshot(forceRender = true)
        }
    }

    fun onOrientationSample(sample: OrientationSample) {
        if (!_isGyroEnabled.value) return
        val raw = Quat(sample.qw, sample.qx, sample.qy, sample.qz).normalize()
        val nextQuat = smoothedQuat?.slerp(raw, GYRO_SLERP_ALPHA) ?: raw
        smoothedQuat = nextQuat
        val rMatrix = nextQuat.toMatrix()
        latestGyroMatrix = rMatrix

        if (needsInitialGyroAlign) {
            needsInitialGyroAlign = false
            gyroYawOffsetDeg = ViewerMath.computeRecenterYawOffsetDeg(
                currentViewYawDeg = _viewState.value.yawDeg,
                rWorldFromDevice = rMatrix,
                displayRotation = currentDisplayRotation()
            )
        }
        applyGyroMatrix(rMatrix)
    }

    fun recenter() {
        onUserInteraction()
        val rMatrix = latestGyroMatrix ?: return
        gyroYawOffsetDeg = ViewerMath.computeRecenterYawOffsetDeg(
            currentViewYawDeg = initialYawDeg,
            rWorldFromDevice = rMatrix,
            displayRotation = currentDisplayRotation()
        )
        applyGyroMatrix(rMatrix)
    }

    fun reset() {
        onUserInteraction()
        val current = _viewState.value
        if (_isGyroEnabled.value) {
            recenter()
            val targetFov = ViewerMath.defaultFovFor(current.projection)
            startTransition(
                target = current.copy(fovYDeg = targetFov),
                durationMs = RESET_ANIM_DURATION_MS
            )
            return
        }
        val targetPitch = if (current.projection == ProjectionMode.LITTLE_PLANET) {
            VIEWER_MIN_PITCH_DEG
        } else {
            initialPitchDeg
        }
        startTransition(
            target = ViewState(
                yawDeg = initialYawDeg,
                pitchDeg = targetPitch,
                rollDeg = VIEWER_DEFAULT_ROLL_DEG,
                fovYDeg = ViewerMath.defaultFovFor(current.projection),
                projection = current.projection
            ),
            durationMs = RESET_ANIM_DURATION_MS
        )
    }

    fun stopMotion() {
        isFlinging = false
        isAnimating = false
        flingVelYawDegPerSec = 0f
        flingVelPitchDegPerSec = 0f
        lastFrameTimeNs = 0L
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun applyGyroMatrix(rMatrix: FloatArray) {
        val uView = ViewerMath.gyroViewMatrix(
            rWorldFromDevice = rMatrix,
            displayRotation = currentDisplayRotation(),
            yawOffsetDeg = gyroYawOffsetDeg
        )
        val (yawDeg, pitchDeg) = ViewerMath.extractYawPitchFromViewMatrix(uView)
        val current = _viewState.value
        val updatedState = current.copy(yawDeg = yawDeg, pitchDeg = pitchDeg, rollDeg = 0f)
        _viewState.value = updatedState
        val snap = RenderSnapshot(
            viewMatrix = uView,
            fovYDeg = updatedState.fovYDeg,
            projection = updatedState.projection,
            cropOriginU = cropOriginU,
            cropOriginV = cropOriginV,
            cropScaleU = cropScaleU,
            cropScaleV = cropScaleV
        )
        _renderSnapshot.value = snap
        onRequestRender(snap)
    }

    private fun startTransition(target: ViewState, durationMs: Float) {
        stopMotion()
        val current = _viewState.value
        if (current == target) return
        animStartState = current
        animEndState = target
        animDurationMs = durationMs
        animStartTimeNs = 0L
        isAnimating = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun onAnimationFrame(frameTimeNanos: Long) {
        if (isAnimating) {
            if (animStartTimeNs == 0L) {
                animStartTimeNs = frameTimeNanos
                choreographer.postFrameCallback(frameCallback)
                return
            }
            val elapsedMs = (frameTimeNanos - animStartTimeNs) * NS_TO_MS
            val rawT = (elapsedMs / animDurationMs).coerceIn(0f, 1f)
            val inv = 1f - rawT
            val eased = 1f - inv * inv * inv

            val deltaYaw = ViewerMath.normalizeYaw(animEndState.yawDeg - animStartState.yawDeg)
            val next = ViewState(
                yawDeg = ViewerMath.normalizeYaw(animStartState.yawDeg + deltaYaw * eased),
                pitchDeg = ViewerMath.clampPitch(
                    animStartState.pitchDeg + (animEndState.pitchDeg - animStartState.pitchDeg) * eased
                ),
                rollDeg = animStartState.rollDeg + (animEndState.rollDeg - animStartState.rollDeg) * eased,
                fovYDeg = ViewerMath.clampFov(
                    animStartState.fovYDeg + (animEndState.fovYDeg - animStartState.fovYDeg) * eased,
                    animEndState.projection
                ),
                projection = animEndState.projection
            )
            updateTouchOrGyroViewState(next)

            if (rawT < 1f) {
                choreographer.postFrameCallback(frameCallback)
            } else {
                isAnimating = false
            }
            return
        }

        if (isFlinging) {
            if (lastFrameTimeNs == 0L) {
                lastFrameTimeNs = frameTimeNanos
                choreographer.postFrameCallback(frameCallback)
                return
            }
            val dtSec = ((frameTimeNanos - lastFrameTimeNs) * NS_TO_SEC).coerceIn(0f, MAX_FRAME_DT_SEC)
            lastFrameTimeNs = frameTimeNanos

            val decay = exp((-FLING_FRICTION_PER_SEC * dtSec).toDouble()).toFloat()
            flingVelYawDegPerSec *= decay
            flingVelPitchDegPerSec *= decay

            val current = _viewState.value
            val nextPitch = ViewerMath.clampPitch(current.pitchDeg + flingVelPitchDegPerSec * dtSec)
            if (abs(nextPitch - current.pitchDeg) < 1e-5f && abs(flingVelPitchDegPerSec) > 0f) {
                flingVelPitchDegPerSec = 0f
            }
            val next = current.copy(
                yawDeg = ViewerMath.normalizeYaw(current.yawDeg + flingVelYawDegPerSec * dtSec),
                pitchDeg = nextPitch
            )
            updateTouchOrGyroViewState(next)

            if (hypot(flingVelYawDegPerSec, flingVelPitchDegPerSec) >= FLING_STOP_SPEED_DEG_PER_SEC) {
                choreographer.postFrameCallback(frameCallback)
            } else {
                isFlinging = false
                flingVelYawDegPerSec = 0f
                flingVelPitchDegPerSec = 0f
            }
        }
    }

    private fun updateTouchOrGyroViewState(next: ViewState, forceRender: Boolean = false) {
        if (next != _viewState.value || forceRender) {
            _viewState.value = next
            refreshSnapshot(forceRender = true)
        }
    }

    private fun refreshSnapshot(forceRender: Boolean) {
        val current = _viewState.value
        val gyroMat = if (_isGyroEnabled.value) latestGyroMatrix else null
        if (gyroMat != null) {
            applyGyroMatrix(gyroMat)
            return
        }
        val snap = buildTouchSnapshot(current)
        _renderSnapshot.value = snap
        if (forceRender) {
            onRequestRender(snap)
        }
    }

    private fun buildTouchSnapshot(state: ViewState): RenderSnapshot {
        return RenderSnapshot(
            viewMatrix = ViewerMath.viewMatrix(state),
            fovYDeg = state.fovYDeg,
            projection = state.projection,
            cropOriginU = cropOriginU,
            cropOriginV = cropOriginV,
            cropScaleU = cropScaleU,
            cropScaleV = cropScaleV
        )
    }

    private fun currentDisplayRotation(): Int {
        val displayRot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { context.display.rotation }.getOrNull()
        } else {
            null
        }
        if (displayRot != null) return displayRot
        @Suppress("DEPRECATION")
        val wm = context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        return wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }
}
