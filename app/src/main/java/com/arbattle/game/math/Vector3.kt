package com.arbattle.game.math

import kotlin.math.sqrt

/**
 * Minimal 3D vector used for arena-space maths (positions, directions, ray casting).
 *
 * Kept allocation-light on purpose: the render loop and the pose broadcaster run at
 * 10-60 Hz and a garbage spike here shows up as a frame hitch on mid-range devices.
 */
data class Vector3(val x: Float, val y: Float, val z: Float) {

    operator fun plus(o: Vector3) = Vector3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vector3) = Vector3(x - o.x, y - o.y, z - o.z)
    operator fun unaryMinus() = Vector3(-x, -y, -z)
    operator fun times(scalar: Float) = Vector3(x * scalar, y * scalar, z * scalar)
    operator fun div(scalar: Float) = Vector3(x / scalar, y / scalar, z / scalar)

    fun dot(o: Vector3): Float = x * o.x + y * o.y + z * o.z

    fun cross(o: Vector3) =
        Vector3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)

    fun lengthSquared(): Float = x * x + y * y + z * z

    fun length(): Float = sqrt(lengthSquared())

    fun normalized(): Vector3 {
        val len = length()
        return if (len < EPSILON) Vector3(0f, 0f, -1f) else Vector3(x / len, y / len, z / len)
    }

    fun lerp(o: Vector3, t: Float) =
        Vector3(x + (o.x - x) * t, y + (o.y - y) * t, z + (o.z - z) * t)

    fun distanceTo(o: Vector3): Float = (this - o).length()

    /** Yaw-only rotation about the world +Y axis. Matches [Quaternion.fromYaw]. */
    fun rotatedYaw(radians: Float): Vector3 {
        val c = kotlin.math.cos(radians)
        val s = kotlin.math.sin(radians)
        return Vector3(x * c + z * s, y, -x * s + z * c)
    }

    fun withY(y: Float) = Vector3(x, y, z)

    override fun toString() = "Vector3(%.3f, %.3f, %.3f)".format(x, y, z)

    companion object {
        const val EPSILON = 1e-5f
        val ZERO = Vector3(0f, 0f, 0f)
        val UP = Vector3(0f, 1f, 0f)
        val FORWARD = Vector3(0f, 0f, -1f)
    }
}