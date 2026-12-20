package app.spherecam.nav

object Routes {
    const val HOME = "home"
    const val GALLERY = "gallery"
    const val VIEWER = "viewer/{sessionId}"
    const val CAPTURE = "capture"
    const val QUEUE = "queue"
    const val SETTINGS = "settings"
    const val SETTINGS_LICENSES = "settings/licenses"
    const val SETTINGS_CAMERA = "settings/camera"
    const val ONBOARDING = "onboarding"

    const val VIEWER_ARG_SESSION_ID = "sessionId"
    const val VIEWER_DEEP_LINK = "spherecam://viewer/{sessionId}"
    const val QUEUE_DEEP_LINK = "spherecam://queue"

    fun viewer(sessionId: String): String = "viewer/$sessionId"
}
