package com.arbattle.game.math

import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Small quaternion implementation for AR pose maths.
 *
 * Only the operations the game actually needs are implemented: construction from an
 * Android column-major 4x4 rotation matrix, yaw extraction, and vector rotation.
 */
data class Quaternion(
    val x: Float,
    val y: Float,
    val z: Float,
    val w: Float
) {

    fun conjugate() = Quaternion(-x, -y, -z, w)

    operator fun times(o: Quaternion) = Quaternion(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z
    )

    /** Rotates [v] by this quaternion (v' = q * v * q^-1). */
    fun rotate(v: Vector3): Vector3 {
        val ix = w * v.x + y * v.z - z * v.y
        val iy = w * v.y + z * v.x - x * v.z
        val iz = w * v.z + x * v.y - y * v.x
        val iw = -x * v.x - y * v.y - z * v.z
        return Vector3(
            ix * w + iw * -x + iy * -z - iz * -y,
            iy * w + iw * -y + iz * -x - ix * -z,
            iz * w + iw * -z + ix * -y - iy * -x
        )
    }

    /**
     * Heading of this rotation, in radians, using the ARCore convention:
     * yaw = 0 faces -Z, positive yaw rotates towards -X.
     */
    fun yaw(): Float {
        val forward = rotate(Vector3.FORWARD)
        return atan2(-forward.x, -forward.z)
    }

    companion object {
        fun identity() = Quaternion(0f, 0f, 0f, 1f)

        fun fromYaw(radians: Float): Quaternion {
            val half = radians * 0.5f
            return Quaternion(0f, kotlin.math.sin(half), 0f, kotlin.math.cos(half))
        }

        fun fromAxisAngle(axis: Vector3, radians: Float): Quaternion {
            val n = axis.normalized()
            val half = radians * 0.5f
            val s = kotlin.math.sin(half)
            return Quaternion(n.x * s, n.y * s, n.z * s, kotlin.math.cos(half))
        }

        /**
         * Extracts the rotation from an Android `float[16]` matrix in column-major
         * order, i.e. exactly what `Pose.toRotationMatrix()` and
         * `android.opengl.Matrix` produce.
         */
        fun fromColumnMajorMatrix(m: FloatArray, offset: Int = 0): Quaternion {
            val m00 = m[offset + 0]; val m01 = m[offset + 4]; val m02 = m[offset + 8]
            val m10 = m[offset + 1]; val m11 = m[offset + 5]; val m12 = m[offset + 9]
            val m20 = m[offset + 2]; val m21 = m[offset + 6]; val m22 = m[offset + 10]

            val trace = m00 + m11 + m22
            return when {
                trace > 0f -> {
                    val s = 0.5f / sqrt(trace + 1f)
                    Quaternion((m21 - m12) * s, (m02 - m20) * s, (m10 - m01) * s, 0.25f / s)
                }

                m00 > m11 && m00 > m22 -> {
                    val s = sqrt(1f + m00 - m11 - m22) * 2f
                    Quaternion(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
                }

                m11 > m22 -> {
                    val s = sqrt(1f + m11 - m00 - m22) * 2f
                    Quaternion((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
                }

                else -> {
                    val s = sqrt(1f + m22 - m00 - m11) * 2f
                    Quaternion((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
                }
            }
        }
    }
}