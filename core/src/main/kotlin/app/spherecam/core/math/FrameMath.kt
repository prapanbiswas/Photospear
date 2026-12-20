package app.spherecam.core.math

// Right-angle step constants matching Android CameraCharacteristics.SENSOR_ORIENTATION.
private const val DEG_0 = 0
private const val DEG_90 = 90
private const val DEG_180 = 180
private const val DEG_270 = 270

/**
 * Coordinate conversions defined by CONTRACT `frames`:
 * - `W`: IMU world (X,Y horizontal, Z up)
 * - `D`: Android portrait device (x right, y top, z toward user; back camera looks along -z_D)
 * - `C`: Stored JPEG camera frame (x right, y down, z forward)
 * - `V`: OpenCV spherical warper world (x right, y down, z forward)
 */
object FrameMath {

    /**
     * Constant orthogonal transformation `M` mapping IMU world `W` vectors into CV world `V`:
     * `x_V = X_W`, `y_V = -Z_W`, `z_V = Y_W` (`det = +1`).
     */
    val imuToCvWorld: Mat3 = Mat3(
        1.0, 0.0, 0.0,
        0.0, 0.0, -1.0,
        0.0, 1.0, 0.0
    )

    /**
     * Back-camera rotation `R_D_from_C(theta) = diag(1, -1, -1) * Rz(theta)` where
     * `sensorOrientationDeg` is in `{0, 90, 180, 270}`.
     */
    fun rDeviceFromCamera(sensorOrientationDeg: Int): Mat3 = when (sensorOrientationDeg) {
        DEG_0 -> Mat3(
            1.0, 0.0, 0.0,
            0.0, -1.0, 0.0,
            0.0, 0.0, -1.0
        )
        DEG_90 -> Mat3(
            0.0, -1.0, 0.0,
            -1.0, 0.0, 0.0,
            0.0, 0.0, -1.0
        )
        DEG_180 -> Mat3(
            -1.0, 0.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 0.0, -1.0
        )
        DEG_270 -> Mat3(
            0.0, 1.0, 0.0,
            1.0, 0.0, 0.0,
            0.0, 0.0, -1.0
        )
        else -> throw IllegalArgumentException(
            "Unsupported sensorOrientationDeg=$sensorOrientationDeg; expected 0, 90, 180, or 270"
        )
    }

    /**
     * Camera-to-IMU-world rotation `R_W_from_C = R_W_from_D * R_D_from_C(theta)`.
     */
    fun rWorldFromCamera(qWorldFromDevice: Quat, sensorOrientationDeg: Int): Mat3 =
        qWorldFromDevice.toMat3() * rDeviceFromCamera(sensorOrientationDeg)

    /**
     * Optical axis direction of the back camera in IMU world `W` (`R_W_from_D * (0, 0, -1)`),
     * independent of sensor mounting orientation `theta`.
     */
    fun cameraForwardWorld(qWorldFromDevice: Quat): Vec3 =
        qWorldFromDevice.rotate(Vec3(0.0, 0.0, -1.0)).normalized()

    /**
     * OpenCV `CameraParams.R` rotation matrix mapping camera rays `C` into CV world `V`:
     * `M * R_W_from_C`.
     */
    fun cvCameraRotation(qWorldFromDevice: Quat, sensorOrientationDeg: Int): Mat3 =
        imuToCvWorld * rWorldFromCamera(qWorldFromDevice, sensorOrientationDeg)
}
