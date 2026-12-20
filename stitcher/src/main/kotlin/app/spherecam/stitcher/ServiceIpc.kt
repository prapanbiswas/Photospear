package app.spherecam.stitcher

/**
 * Shared IPC constants, actions, extras, Messenger message codes, and Bundle keys
 * defined by CONTRACT `service_ipc` and CONTRACT `runtime_files`.
 */
object ServiceIpc {

    // Explicit Intent actions targeting app.spherecam.stitcher.StitchService.
    const val ACTION_ENQUEUE = "app.spherecam.action.ENQUEUE"
    const val ACTION_CANCEL = "app.spherecam.action.CANCEL"
    const val ACTION_RETRY = "app.spherecam.action.RETRY"
    const val ACTION_RESUME_QUEUE = "app.spherecam.action.RESUME_QUEUE"
    const val ACTION_REMOVE = "app.spherecam.action.REMOVE"
    const val ACTION_SET_PREFS = "app.spherecam.action.SET_PREFS"

    // Intent extras for service commands.
    const val EXTRA_JOB_ID = "extra.JOB_ID"
    const val EXTRA_SESSION_ID = "extra.SESSION_ID"
    const val EXTRA_PRESET = "extra.PRESET"
    const val EXTRA_JPEG_QUALITY = "extra.JPEG_QUALITY"
    const val EXTRA_CANVAS_WIDTH = "extra.CANVAS_WIDTH"
    const val EXTRA_BUMP_DEGRADE = "extra.BUMP_DEGRADE"
    const val EXTRA_KEEP_BOTH = "extra.KEEP_BOTH"
    const val EXTRA_STITCH_ONLY_CHARGING = "extra.STITCH_ONLY_CHARGING"
    const val EXTRA_FORCE_CHARGING_OVERRIDE = "extra.FORCE_CHARGING_OVERRIDE"
    const val EXTRA_STARTED_AS_FGS = "extra.STARTED_AS_FGS"

    // Messenger `what` codes (CONTRACT service_ipc).
    const val MSG_REGISTER_CLIENT = 1
    const val MSG_UNREGISTER_CLIENT = 2
    const val MSG_PROGRESS = 3
    const val MSG_JOB_STATE = 4
    const val MSG_QUEUE_SNAPSHOT = 5
    const val MSG_REQUEST_SNAPSHOT = 6
    const val MSG_GATE_STATE = 7

    // Messenger Bundle keys (case-sensitive per CONTRACT service_ipc).
    const val KEY_JOB_ID = "jobId"
    const val KEY_STAGE_ID = "stageId"
    const val KEY_TENTHS_OF_PERCENT = "tenthsOfPercent"
    const val KEY_CURRENT = "current"
    const val KEY_TOTAL = "total"
    const val KEY_STATE = "state"
    const val KEY_ERROR_CODE = "errorCode"
    const val KEY_ERROR_MESSAGE = "errorMessage"
    const val KEY_MEDIA_URI = "mediaUri"
    const val KEY_JSON = "json"
    const val KEY_GATE_REASON = "gateReason"

    // Disk layout relative to context.filesDir (CONTRACT runtime_files).
    const val SESSIONS_DIR_NAME = "sessions"
    const val QUEUE_DIR_NAME = "queue"
    const val QUEUE_FILE_NAME = "queue.json"
    const val STITCH_PREFS_FILE_NAME = "stitch_prefs.json"
    const val GATE_STATE_FILE_NAME = "gate_state.json"
    const val LOGS_DIR_NAME = "logs"
    const val LOG_FILE_NAME = "stitcher.log"
    const val WORK_DIR_NAME = "work"

    // WakeLock parameters per CONTRACT service_ipc.
    const val WAKE_LOCK_TAG = "spherecam:stitch"
    const val WAKE_LOCK_TIMEOUT_MS = 60L * 60L * 1000L

    // Deep-link URIs handled by MainActivity / AppNavHost.
    const val VIEWER_DEEP_LINK_PREFIX = "spherecam://viewer/"
    const val QUEUE_DEEP_LINK_URI = "spherecam://queue"
}
