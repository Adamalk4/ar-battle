package com.arbattle.game.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import com.arbattle.game.R
import com.arbattle.game.core.Logx
import com.arbattle.game.game.WeaponSpec

/**
 * Short synthesized SFX (see tools/gen_sounds.py) played through a [SoundPool].
 *
 * Sounds load asynchronously; playing before load completes is a silent no-op,
 * which is fine for the first fraction of a second after launch. Call [release]
 * from the activity's onDestroy.
 */
class SoundManager(context: Context) {

    companion object {
        private const val SCOPE = "Sound"
    }

    private val pool: SoundPool = SoundPool.Builder()
        .setMaxStreams(6)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()

    private val gunshotId = pool.load(context, R.raw.gunshot, 1)
    private val gunshotSmgId = pool.load(context, R.raw.gunshot_smg, 1)
    private val gunshotSniperId = pool.load(context, R.raw.gunshot_sniper, 1)
    private val reloadId = pool.load(context, R.raw.reload, 1)
    private val hitmarkerId = pool.load(context, R.raw.hitmarker, 1)
    private val emptyClickId = pool.load(context, R.raw.empty_click, 1)
    private val damageThudId = pool.load(context, R.raw.damage_thud, 1)

    private var released = false

    private fun play(id: Int, volume: Float = 1f, rate: Float = 1f) {
        if (released || id == 0) return
        pool.play(id, volume, volume, 1, 0, rate.coerceIn(0.5f, 2f))
    }

    fun gunshot() = play(gunshotId, 0.95f)

    /** Per-weapon gunshot: SMG lighter/faster, sniper heavy with long tail. */
    fun gunshot(weapon: WeaponSpec) = when (weapon) {
        WeaponSpec.PISTOL -> play(gunshotId, 0.95f)
        WeaponSpec.SMG -> play(gunshotSmgId, 0.85f)
        WeaponSpec.SNIPER -> play(gunshotSniperId, 1f)
    }

    fun reload() = play(reloadId, 0.9f)

    /** Shared reload recording, pitch-stretched to the weapon's reload time. */
    fun reload(weapon: WeaponSpec) = play(reloadId, 0.9f, weapon.reloadRate)

    fun hitmarker() = play(hitmarkerId, 0.8f)

    /** Bright pickup confirm (hitmarker tick pitched up). */
    fun pickup() = play(hitmarkerId, 0.9f, 1.5f)
    fun emptyClick() = play(emptyClickId, 0.9f)
    fun damageThud() = play(damageThudId, 1f)

    fun release() {
        if (released) return
        released = true
        pool.release()
        Logx.d(SCOPE, "released")
    }
}
