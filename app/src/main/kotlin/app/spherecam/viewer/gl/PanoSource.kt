package app.spherecam.viewer.gl

sealed interface PanoSource {
    data class FileSource(val path: String) : PanoSource
}
