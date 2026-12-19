package com.arbattle.game.ar

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.arbattle.game.core.Logx
import com.arbattle.game.math.Vector3
import kotlin.math.atan2

/**
 * Lightweight IMU orientation tracker for camera-only devices (no ARCore).
 *
 * Uses `TYPE_GAME_ROTATION_VECTOR` (or `TYPE_ROTATION_VECTOR` as fallback) to track the
 * rear camera's heading and pitch so `Sync arena`, pose broadcasting, and `FIRE` work
 * without ARCore. Position stays fixed because IMU alone cannot reliably measure translation.
 */
class SensorPoseTracker(
    context: Context,
    private val trackingManager: ARTrackingManager
) : SensorEventListener {

    companion object {
        private const val SCOPE = "SensorPose"
    }

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val rotationMatrix = FloatArray(9)
    private var running = false

    fun start() {
        if (running) return
        val manager = sensorManager
        val sensor = manager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: manager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        if (manager == null || sensor == null) {
            Logx.w(SCOPE, "no rotation vector sensor; using static forward pose")
            trackingManager.onCameraOnlyPoseUpdated(Vector3.FORWARD, 0f)
            running = true
            return
        }

        // Seed immediately so Sync arena works even before the first sensor callback arrives.
        trackingManager.onCameraOnlyPoseUpdated(Vector3.FORWARD, 0f)
        running = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        Logx.i(SCOPE, "started (${sensor.name}, registered=$running)")
    }

    fun stop() {
        if (!running) return
        sensorManager?.unregisterListener(this)
        running = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_ROTATION_VECTOR
        ) {
            return
        }
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)

        // Rear camera looks along -Z in device coordinates; column 2 negated in world ENU.
        val enuX = -rotationMatrix[2]
        val enuY = -rotationMatrix[5]
        val enuZ = -rotationMatrix[8]

        // Map ENU (X=East, Y=North, Z=Up) to ARCore world (X=East, Y=Up, Z=-North).
        val forward = Vector3(enuX, enuZ, -enuY).normalized()
        if (forward.lengthSquared() < 1e-6f) return

        val yaw = atan2(-forward.x, -forward.z)
        trackingManager.onCameraOnlyPoseUpdated(forward, yaw)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
