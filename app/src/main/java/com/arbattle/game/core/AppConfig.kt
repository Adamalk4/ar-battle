package com.arbattle.game.core

import com.arbattle.game.BuildConfig

/**
 * Static tuning knobs that are not part of the match rules.
 *
 * Match rules live in [com.arbattle.game.game.GameConfig] because the server can
 * override them per room; these are device/network constants.
 */
object AppConfig {

    /** WebSocket endpoint used when the lobby field is left blank. */
    val defaultServerUrl: String = BuildConfig.DEFAULT_SERVER_URL

    /** How often this client broadcasts its camera pose to the server (Hz). */
    const val POSE_BROADCAST_HZ = 10

    /** How often the server pushes authoritative state to clients (Hz). */
    const val STATE_BROADCAST_HZ = 10

    /** Maximum weapon range in arena metres. Shots beyond this do not register. */
    const val WEAPON_RANGE_M = 25f

    /** Radius of the virtual player marker used for hit detection, in metres. */
    const val PLAYER_MARKER_RADIUS_M = 0.6f

    /** Joystick movement arena: horizontal radius (m) from arena centre. */
    const val ARENA_RADIUS_M = 9f

    /** Joystick run speed (m/s); the server caps pose speed at 4 m/s. */
    const val MOVE_SPEED_MPS = 3.2f

    /** How far a virtual target may drift from the arena centre before it is culled. */
    const val TARGET_SPAWN_RADIUS_M = 12f

    /** Reconnect attempts before giving up and returning to the lobby. */
    const val MAX_RECONNECT_ATTEMPTS = 3

    /** Base delay between reconnect attempts; grows exponentially (ms). */
    const val RECONNECT_BASE_DELAY_MS = 1_000L

    /** WebSocket read/write timeouts (ms). */
    const val SOCKET_TIMEOUT_MS = 8_000

    /**
     * Set to false to skip the ARCore session entirely and stay in CameraX-only mode.
     * Useful when iterating on UI or multiplayer code on a device without ARCore.
     */
    const val ENABLE_ARCORE = true

    /** Log tag shared by every module. */
    const val TAG = "ARBattle"

    /**
     * Verbose logging is on for debug builds only. Set to `false` to silence output
     * while profiling; release builds should never enable it.
     */
    val ENABLE_DEBUG_LOGS: Boolean = BuildConfig.DEBUG
}