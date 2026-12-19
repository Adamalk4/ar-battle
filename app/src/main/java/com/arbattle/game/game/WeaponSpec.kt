package com.arbattle.game.game

import android.graphics.Color

/**
 * The three Phase 2 weapons. Values mirror the shared server spec exactly;
 * the server remains authoritative for damage/ammo, this table drives the
 * local HUD, cooldown prediction, reload animation and viewmodel.
 */
enum class WeaponSpec(
    val id: String,
    val label: String,
    val bodyDamage: Int,
    val headshotDamage: Int,
    val cooldownMs: Long,
    val magSize: Int,
    val reloadMs: Long,
    val accentColor: Int,
    /** SoundPool playback rate for the shared reload recording. */
    val reloadRate: Float,
    /** Recoil kick multiplier for the viewmodel. */
    val recoilScale: Float,
    /** Effective range in metres; crosshair-on-target only inside this. */
    val rangeM: Float
) {
    PISTOL("pistol", "PISTOL", 18, 36, 450L, 12, 1_600L,
        Color.rgb(0, 229, 255), 1.0f, 1.0f, 25f),
    SMG("smg", "SMG", 10, 20, 150L, 30, 2_000L,
        Color.rgb(255, 176, 32), 0.8f, 0.45f, 20f),
    SNIPER("sniper", "SNIPER", 55, 110, 1_500L, 5, 2_600L,
        Color.rgb(255, 59, 48), 0.62f, 2.1f, 40f);

    companion object {
        fun fromId(id: String?): WeaponSpec =
            entries.firstOrNull { it.id == id?.lowercase() } ?: PISTOL
    }
}
