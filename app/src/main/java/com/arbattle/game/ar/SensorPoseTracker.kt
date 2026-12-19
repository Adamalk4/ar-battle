package com.arbattle.game.ar

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.arbattle.game.core.Logx
import com.arbattle.game.math.Vector3
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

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

        /**
         * Low-pass time constant for aim smoothing. At the ~50 Hz game sensor rate
         * this gives alpha ~= 0.36 per sample: hand tremor is damped hard while a
         * deliberate turn still lands within ~2-3 samples. Large deltas (flicks)
         * bypass most of the filter via [FLICK_ALPHA] so fast turns stay responsive.
         */
        private const val SMOOTH_TAU_MS = 45f
        private const val FLICK_THRESHOLD_RAD = 0.35f
        private const val FLICK_ALPHA = 0.75f
    }

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val rotationMatrix = FloatArray(9)
    private var running = false

    // Smoothed aim angles; NaN until the first sample seeds them.
    private var smoothYaw = Float.NaN
    private var smoothPitch = Float.NaN
    private var lastSampleNs = 0L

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
        smoothYaw = Float.NaN
        smoothPitch = Float.NaN
        lastSampleNs = 0L
    }

    /** Shortest signed angular difference a-b, wrapped to [-PI, PI]. */
    private fun wrapDelta(a: Float, b: Float): Float {
        var d = a - b
        val pi = Math.PI.toFloat()
        while (d > pi) d -= 2f * pi
        while (d < -pi) d += 2f * pi
        return d
    }

    /**
     * Exponential low-pass on yaw/pitch with wrap handling. Alpha adapts to the
     * real sample interval (dt / tau), and big flicks use a floor alpha so the
     * crosshair never feels like it is dragging behind a fast turn.
     */
    private fun smoothAngles(rawYaw: Float, rawPitch: Float, timestampNs: Long): Pair<Float, Float> {
        if (smoothYaw.isNaN() || lastSampleNs == 0L) {
            smoothYaw = rawYaw
            smoothPitch = rawPitch
            lastSampleNs = timestampNs
            return smoothYaw to smoothPitch
        }
        val dtMs = ((timestampNs - lastSampleNs) / 1_000_000L).toFloat().coerceIn(1f, 100f)
        lastSampleNs = timestampNs
        var alpha = 1f - exp(-dtMs / SMOOTH_TAU_MS)
        val yawDelta = wrapDelta(rawYaw, smoothYaw)
        val pitchDelta = rawPitch - smoothPitch
        if (kotlin.math.abs(yawDelta) > FLICK_THRESHOLD_RAD ||
            kotlin.math.abs(pitchDelta) > FLICK_THRESHOLD_RAD
        ) {
            alpha = maxOf(alpha, FLICK_ALPHA)
        }
        smoothYaw += yawDelta * alpha
        smoothPitch += pitchDelta * alpha
        return smoothYaw to smoothPitch
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_ROTATION_VECTOR
        ) {
            return
        }
        // A NaN/infinite sample would poison the smoothed aim forever; drop it.
        if (event.values.any { !it.isFinite() }) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)

        // Rear camera looks along -Z in device coordinates; column 2 negated in world ENU.
        val enuX = -rotationMatrix[2]
        val enuY = -rotationMatrix[5]
        val enuZ = -rotationMatrix[8]

        // Map ENU (X=East, Y=North, Z=Up) to ARCore world (X=East, Y=Up, Z=-North).
        val forward = Vector3(enuX, enuZ, -enuY).normalized()
        if (!forward.x.isFinite() || !forward.y.isFinite() || !forward.z.isFinite()) return
        if (forward.lengthSquared() < 1e-6f) return

        val rawYaw = atan2(-forward.x, -forward.z)
        val rawPitch = asin(forward.y.coerceIn(-1f, 1f))
        val (yaw, pitch) = smoothAngles(rawYaw, rawPitch, event.timestamp)
        // Rebuild the forward vector from the smoothed angles (yaw 0 = -Z).
        val cosPitch = cos(pitch)
        val smoothedForward = Vector3(
            -cosPitch * sin(yaw),
            sin(pitch),
            -cosPitch * cos(yaw)
        ).normalized()
        trackingManager.onCameraOnlyPoseUpdated(smoothedForward, yaw)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
