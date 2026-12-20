package app.spherecam.core.capture

/**
 * Capture timing, hysteresis, and angular speed limits from CONTRACT `frames`.
 */
object CaptureTuning {
    // Reticle must enter within this angle of the target node to begin holding (CONTRACT frames).
    const val ENTER_ALIGN_DEG: Double = 3.5

    // Hysteresis exit threshold: aligned state breaks only beyond this angle (CONTRACT frames).
    const val LEAVE_ALIGN_DEG: Double = 5.5

    // Minimum steady-hold duration before automatic shutter fire (CONTRACT frames).
    const val HOLD_MS: Long = 350L

    // Upper speed clamp so even ultra-short exposures still limit hand jerk (CONTRACT frames).
    const val MAX_SPEED_CAP_DEG_S: Double = 12.0

    // Lower speed clamp so slow exposures remain reachable handheld (CONTRACT frames).
    const val MIN_SPEED_FLOOR_DEG_S: Double = 1.0

    // Maximum allowed motion blur during exposure in pixels (CONTRACT frames).
    const val MAX_BLUR_PX: Double = 1.5

    // Timeout after which a dim-scene aligned hold fires below 2x floor (CONTRACT frames).
    const val PATIENCE_MS: Long = 2500L

    // Mandatory cooldown interval immediately after a capture fires (CONTRACT frames).
    const val COOLDOWN_MS: Long = 600L

    // Sliding window length for quaternion-difference angular speed estimation (CONTRACT frames).
    const val VELOCITY_WINDOW_MS: Long = 120L

    // Minimum sample span before angular speed estimation yields a non-null reading (Prompt 06).
    const val MIN_VELOCITY_SPAN_MS: Long = 30L

    // Timestamp gap threshold above which sensor stream continuity is reset (Prompt 06).
    const val VELOCITY_JUMP_RESET_MS: Long = 500L

    // Fallback angular speed budget when exposure duration is unknown (Prompt 06).
    const val UNKNOWN_EXPOSURE_DEFAULT_SPEED_DEG_S: Double = 6.0

    // Multiplier on MIN_SPEED_FLOOR_DEG_S permitted during the patience fallback (CONTRACT frames).
    const val PATIENCE_FLOOR_MULTIPLIER: Double = 2.0

    // Maximum device roll angle before capture arming is blocked (CONTRACT frames).
    const val MAX_ROLL_DEG: Double = 20.0

    // Pitch magnitude above which roll gating is ignored near zenith/nadir (CONTRACT frames).
    const val ROLL_IGNORE_PITCH_THRESHOLD_DEG: Double = 80.0

    // Minimum number of captured frames required before manual finish is allowed (CONTRACT frames).
    const val MIN_FRAMES_TO_FINISH: Int = 8

    // Elapsed IMU silence duration before flagging a stalled sensor stream (CONTRACT frames).
    const val SENSOR_STALL_MS: Long = 500L

    // Maximum angular error from the nearest uncaptured node for manual shutter trigger (CONTRACT frames).
    const val MANUAL_FIRE_MAX_ERR_DEG: Double = 10.0

    // Temporal padding added before and after exposure for IMU quaternion averaging (CONTRACT frames).
    const val QUAT_WINDOW_PAD_MS: Long = 30L

    // Fallback trailing averaging window when camera and IMU timestamps are not comparable (CONTRACT frames).
    const val QUAT_FALLBACK_WINDOW_MS: Long = 150L

    // Cooldown applied after a failed shutter before automatic firing re-arms (Prompt 08 Req 4).
    const val FAILED_SHOT_COOLDOWN_MS: Long = 1000L

    // Maximum camera pitch magnitude allowed to start capture so user begins near the horizon (Prompt 09).
    const val START_MAX_ABS_PITCH_DEG: Double = 60.0

    // Extra post-shot cooldown after a 3-shot HDR burst (Prompt 24; leaves HOLD_MS unchanged).
    const val HDR_EXTRA_COOLDOWN_MS: Long = 300L
}
