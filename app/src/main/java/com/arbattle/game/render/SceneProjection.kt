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
    val distanceM: Float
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
