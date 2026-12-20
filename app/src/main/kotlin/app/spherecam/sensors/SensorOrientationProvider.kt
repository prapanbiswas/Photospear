package app.spherecam.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emptyFlow

class SensorOrientationProvider(context: Context) : OrientationProvider {

    private val sensorManager: SensorManager? =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val sensor: Sensor?
    override val sensorKind: SensorKind

    init {
        val game = sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (game != null) {
            sensor = game
            sensorKind = SensorKind.GAME
        } else {
            val magnetic = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            if (magnetic != null) {
                sensor = magnetic
                sensorKind = SensorKind.MAGNETIC
            } else {
                sensor = null
                sensorKind = SensorKind.NONE
            }
        }
    }

    private val sampleFlow: Flow<OrientationSample> = if (sensorManager == null || sensor == null) {
        emptyFlow()
    } else {
        callbackFlow {
            val quat = FloatArray(QUAT_ARRAY_SIZE)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.values.size < MIN_ROTATION_VECTOR_VALUES) return
                    SensorManager.getQuaternionFromVector(quat, event.values)
                    trySend(
                        OrientationSample(
                            timestampNs = event.timestamp,
                            qw = quat[0],
                            qx = quat[1],
                            qy = quat[2],
                            qz = quat[3],
                            accuracy = event.accuracy
                        )
                    )
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }

            val registered = sensorManager.registerListener(
                listener,
                sensor,
                SensorManager.SENSOR_DELAY_GAME
            )
            if (!registered) {
                close()
                return@callbackFlow
            }
            awaitClose {
                sensorManager.unregisterListener(listener)
            }
        }
    }

    override fun samples(): Flow<OrientationSample> = sampleFlow

    companion object {
        // 4 elements [w, x, y, z] returned by SensorManager.getQuaternionFromVector.
        private const val QUAT_ARRAY_SIZE = 4

        // Minimum vector components needed by Android rotation-vector sensors.
        private const val MIN_ROTATION_VECTOR_VALUES = 3
    }
}
