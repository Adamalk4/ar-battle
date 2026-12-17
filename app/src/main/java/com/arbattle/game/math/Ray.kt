package com.arbattle.game.math

import kotlin.math.abs

/**
 * A ray in arena space, used for hit detection.
 *
 * The same intersection test runs on the client (instant visual feedback) and on the
 * authoritative Rust server (damage validation), so the two results must agree.
 */
data class Ray(val origin: Vector3, val direction: Vector3) {

    /**
     * Distance along this ray to the nearest point of the sphere, or `null` when the
     * ray misses. Returns the entry distance so callers can clamp by weapon range.
     */
    fun intersectSphere(center: Vector3, radius: Float): Float? {
        val toCenter = center - origin
        val projection = toCenter.dot(direction)
        if (projection < 0f) return null // sphere is behind the ray

        val perpendicularSquared = toCenter.lengthSquared() - projection * projection
        val radiusSquared = radius * radius
        if (perpendicularSquared > radiusSquared) return null

        val offset = kotlin.math.sqrt((radiusSquared - perpendicularSquared).coerceAtLeast(0f))
        return (projection - offset).coerceAtLeast(0f)
    }

    /** Point on the ray at [t]. */
    fun pointAt(t: Float) = origin + direction * t

    companion object {
        /**
         * Ray-sphere test with a small angular tolerance, so that a slightly-off aim at
         * a distant marker still registers. [angularTolerance] is in radians.
         */
        fun hitsSphere(
            origin: Vector3,
            direction: Vector3,
            center: Vector3,
            radius: Float,
            maxRange: Float,
            angularTolerance: Float = 0.02f
        ): Boolean {
            val toCenter = center - origin
            val distance = toCenter.length()
            if (distance > maxRange) return false

            val forward = direction.normalized()
            val toward = toCenter.normalized()
            // Angle between the shot direction and the direction to the target.
            val cosAngle = (forward.dot(toward)).coerceIn(-1f, 1f)
            val angle = kotlin.math.acos(cosAngle)
            if (angle <= angularTolerance) return true

            // Otherwise require a genuine geometric intersection within range.
            val hit = rayOf(origin, forward).intersectSphere(center, radius)
            return hit != null && hit <= maxRange
        }

        private fun rayOf(origin: Vector3, direction: Vector3) = Ray(origin, direction)

        /** True when [a] and [b] are within [tolerance] on every axis. */
        fun nearlyEqual(a: Float, b: Float, tolerance: Float = 1e-3f) = abs(a - b) <= tolerance
    }
}