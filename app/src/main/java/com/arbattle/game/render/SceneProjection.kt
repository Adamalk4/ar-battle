package com.arbattle.game.render

/** One opponent projected to screen space for the canvas overlay. */
data class ProjectedOpponent(
    val name: String,
    val healthRatio: Float,
    val screenX: Float,
    val screenY: Float,
    val onScreen: Boolean,
    /** Bearing relative to aim: 0 ahead, positive = to the left. */
    val bearingRad: Float,
    val distanceM: Float,
    /** VS teammate (blue marker, name + HP); false = enemy / FFA opponent. */
    val isTeammate: Boolean = false,
    /** Current HP for the teammate label; 0 when unknown. */
    val health: Int = 0,
    /**
     * Edge-arrow direction in screen space (unit vector, x right, y down)
     * for when this opponent is off-screen. Includes pitch, so an opponent
     * below the FOV arrows down, not up. Default points up.
     */
    val arrowDirX: Float = 0f,
    val arrowDirY: Float = -1f,
    /** Visual circle radius (px) matching the 0.60 m server hit sphere. */
    val markerRadiusPx: Float = 0f
)

/** One loot item projected to screen space for the canvas overlay. */
data class ProjectedLoot(
    val id: String,
    val type: String,
    val label: String,
    val screenX: Float,
    val screenY: Float,
    val onScreen: Boolean,
    val distanceM: Float,
    val aimed: Boolean
)

/** Everything the canvas overlay needs for one frame. */
data class SceneProjection(
    val opponents: List<ProjectedOpponent> = emptyList(),
    val loot: List<ProjectedLoot> = emptyList()
)
