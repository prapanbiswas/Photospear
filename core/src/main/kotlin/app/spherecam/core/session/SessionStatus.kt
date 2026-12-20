package app.spherecam.core.session

import kotlinx.serialization.Serializable

@Serializable
enum class SessionStatus {
    CAPTURING,
    CAPTURED,
    QUEUED,
    STITCHING,
    DONE,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == DONE || this == FAILED || this == CANCELLED

    val isStitchable: Boolean
        get() = this == CAPTURED || this == FAILED || this == CANCELLED || this == DONE
}
