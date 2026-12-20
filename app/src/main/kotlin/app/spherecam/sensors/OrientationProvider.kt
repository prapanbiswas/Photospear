package app.spherecam.sensors

import kotlinx.coroutines.flow.Flow

enum class SensorKind {
    GAME,
    MAGNETIC,
    NONE
}

data class OrientationSample(
    val timestampNs: Long,
    val qw: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val accuracy: Int
)

interface OrientationProvider {
    val sensorKind: SensorKind
    fun samples(): Flow<OrientationSample>
}
