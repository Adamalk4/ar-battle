package com.arbattle.game.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.arbattle.game.game.WeaponSpec
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * First-person hand + pistol viewmodel, drawn entirely in code on a [Canvas].
 *
 * The pistol points up-left toward the crosshair from the bottom-right corner and
 * never covers screen centre. Animations are timestamp-driven (no animator objects
 * to leak): recoil kick + muzzle flash + slide cycle on [onFire], a dip/tilt with
 * magazine out/in over the reload duration on [startReload], and a gentle idle
 * sway while visible. The view only invalidates itself while visible.
 */
class WeaponView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    // Reused every frame: onDraw must not allocate Path/RectF/list objects.
    private val path = Path()
    private val rect = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** Equipped weapon; changes silhouette, accent, recoil and muzzle position. */
    var weapon: WeaponSpec = WeaponSpec.PISTOL
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var fireAtMs = -10_000L
    private var reloadStartMs = -10_000L
    private var reloadDurationMs = 1_600L

    val isReloadAnimating: Boolean
        get() = System.currentTimeMillis() - reloadStartMs < reloadDurationMs

    init {
        // Decorative overlay: never intercept touches meant for FIRE / RELOAD.
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun onFire() {
        fireAtMs = System.currentTimeMillis()
        invalidate()
    }

    fun startReload(durationMs: Long) {
        reloadStartMs = System.currentTimeMillis()
        reloadDurationMs = durationMs.coerceAtLeast(200L)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val now = System.currentTimeMillis()

        // Design space 420x320, scaled to fit; muzzle at ~(78, 84), grip ~(300, 250).
        val scale = min(width / 420f, height / 320f)
        canvas.save()
        canvas.translate(width - 420f * scale, height - 320f * scale)
        canvas.scale(scale, scale)

        // Idle sway (breathing) — subtle so aim still feels steady.
        val swayX = sin(now / 620.0).toFloat() * 3.5f
        val swayY = cos(now / 840.0).toFloat() * 2.5f

        // Recoil: fast kick back/down + muzzle rise, recovering over ~220 ms.
        val fireAge = (now - fireAtMs).toFloat()
        val recoilBase = if (fireAge in 0f..220f) {
            val t = fireAge / 220f
            (1f - t) * (1f - t)
        } else 0f
        val recoil = recoilBase * weapon.recoilScale
        // Slide cycles back in the first ~90 ms, then returns.
        val slideBack = when {
            fireAge in 0f..45f -> fireAge / 45f
            fireAge in 45f..130f -> 1f - (fireAge - 45f) / 85f
            else -> 0f
        }

        // Reload: dip + tilt for the whole duration; magazine slides out early,
        // back in late (matching the two-stage reload sound).
        val reloadAge = now - reloadStartMs
        val reloadT = if (reloadAge in 0 until reloadDurationMs) {
            reloadAge.toFloat() / reloadDurationMs
        } else -1f
        val dip = if (reloadT >= 0f) sin(reloadT * Math.PI).toFloat() else 0f
        val magOut = when {
            reloadT < 0f -> 0f
            reloadT < 0.18f -> reloadT / 0.18f
            reloadT < 0.55f -> 1f
            reloadT < 0.78f -> 1f - (reloadT - 0.55f) / 0.23f
            else -> 0f
        }

        canvas.translate(swayX + recoil * 16f, swayY + recoil * 10f + dip * 42f)
        // Rotate about the grip: recoil muzzle-rise, reload tilt down-left.
        canvas.rotate(-recoil * 5f + dip * 14f, 300f, 250f)

        drawArmAndHand(canvas, magOut)
        drawPistol(canvas, slideBack, magOut)
        drawFingers(canvas)

        if (fireAge in 0f..70f) drawMuzzleFlash(canvas, 1f - fireAge / 70f)

        canvas.restore()

        // Keep animating while visible (idle sway); stops when GONE.
        if (visibility == VISIBLE) postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------------ parts

    private fun drawArmAndHand(canvas: Canvas, magOut: Float) {
        // Forearm entering from bottom-right (sleeve + wrist).
        fill.color = Color.rgb(38, 52, 66)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(420f, 320f); lineTo(420f, 238f); lineTo(348f, 262f)
            lineTo(330f, 320f); close()
        }, fill)
        fill.color = Color.rgb(196, 138, 96) // skin
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(356f, 252f); lineTo(322f, 238f); lineTo(306f, 276f)
            lineTo(330f, 320f); lineTo(368f, 320f); lineTo(366f, 272f); close()
        }, fill)
        // Palm heel behind the grip.
        canvas.drawRoundRect(rect.apply { set(292f, 196f, 352f, 292f) }, 26f, 26f, fill)
        // Support-hand fingers under the magazine during reload (mag swap hand).
        if (magOut > 0.02f) {
            fill.color = Color.rgb(182, 124, 84)
            val y = 292f + magOut * 34f
            canvas.drawRoundRect(rect.apply { set(238f, y, 300f, y + 30f) }, 14f, 14f, fill)
        }
    }

    private fun drawPistol(canvas: Canvas, slideBack: Float, magOut: Float) {
        val slideDx = slideBack * 20f
        val slideDy = slideBack * 7f

        // Magazine (slides down out of the grip while reloading).
        fill.color = Color.rgb(52, 58, 66)
        canvas.save()
        canvas.translate(magOut * 10f, magOut * 62f)
        canvas.rotate(9f, 272f, 250f)
        canvas.drawRoundRect(rect.apply { set(254f, 238f, 292f, 312f) }, 7f, 7f, fill)
        fill.color = Color.rgb(30, 34, 40)
        canvas.drawRoundRect(rect.apply { set(250f, 302f, 296f, 316f) }, 5f, 5f, fill) // baseplate
        canvas.restore()

        // Grip, angled back toward the hand.
        fill.color = Color.rgb(34, 38, 46)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(238f, 168f); lineTo(292f, 182f); lineTo(312f, 272f)
            lineTo(262f, 288f); lineTo(238f, 210f); close()
        }, fill)
        // Grip texture lines.
        stroke.color = Color.argb(120, 0, 0, 0)
        stroke.strokeWidth = 3f
        for (i in 0..3) {
            val y = 206f + i * 18f
            canvas.drawLine(252f + i * 3f, y, 296f + i * 3f, y + 10f, stroke)
        }

        // Frame + trigger guard.
        fill.color = Color.rgb(44, 50, 60)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(120f, 132f); lineTo(292f, 168f); lineTo(292f, 190f)
            lineTo(150f, 162f); close()
        }, fill)
        stroke.color = Color.rgb(28, 32, 40)
        stroke.strokeWidth = 9f
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(196f, 156f); quadTo(206f, 196f, 240f, 196f); lineTo(244f, 172f)
        }, stroke)
        // Trigger.
        stroke.strokeWidth = 6f
        canvas.drawLine(226f, 166f, 220f, 188f, stroke)

        // Slide + barrel, pointing up-left; cycles back on fire.
        canvas.save()
        canvas.translate(slideDx, slideDy)
        fill.color = Color.rgb(58, 66, 78)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(66f, 66f)          // muzzle top
            lineTo(272f, 122f)        // rear of slide
            lineTo(288f, 158f)
            lineTo(96f, 112f)         // underside
            lineTo(62f, 92f)
            close()
        }, fill)
        // Slide top highlight + side shading.
        fill.color = Color.rgb(96, 108, 124)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(66f, 66f); lineTo(272f, 122f); lineTo(276f, 134f)
            lineTo(84f, 84f); close()
        }, fill)
        fill.color = Color.argb(90, 0, 0, 0)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(96f, 112f); lineTo(288f, 158f); lineTo(284f, 168f)
            lineTo(110f, 124f); close()
        }, fill)
        // Muzzle face + bore.
        fill.color = Color.rgb(24, 27, 33)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(66f, 66f); lineTo(84f, 84f); lineTo(96f, 112f); lineTo(62f, 92f); close()
        }, fill)
        fill.color = Color.BLACK
        canvas.drawCircle(74f, 86f, 6f, fill)
        // Rear serrations.
        stroke.color = Color.argb(150, 10, 12, 16)
        stroke.strokeWidth = 4f
        for (i in 0..3) {
            val x = 238f + i * 11f
            canvas.drawLine(x, 114f + i * 3f, x + 6f, 140f + i * 3f, stroke)
        }
        // Sights: front post + rear notch block.
        fill.color = Color.rgb(20, 23, 29)
        canvas.drawRect(rect.apply { set(88f, 58f, 96f, 74f) }, fill)
        canvas.drawRect(rect.apply { set(252f, 104f, 274f, 122f) }, fill)
        fill.color = Color.rgb(0, 229, 255)
        canvas.drawCircle(92f, 62f, 3f, fill) // fibre-optic front dot
        canvas.restore()

        drawWeaponVariant(canvas)

        // Outline pass for readability against bright camera backgrounds.
        stroke.color = Color.argb(110, 0, 0, 0)
        stroke.strokeWidth = 2.5f
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(66f, 66f); lineTo(272f, 122f); lineTo(288f, 158f)
            lineTo(312f, 272f); lineTo(262f, 288f); lineTo(238f, 210f)
            lineTo(150f, 162f); lineTo(96f, 112f); lineTo(62f, 92f); close()
        }, stroke)
    }

    /**
     * Per-weapon silhouette: SMG gets a longer receiver, curved magazine and
     * stock; sniper gets a long thin barrel, scope and bolt. Accent stripe in
     * the weapon colour (cyan pistol / amber SMG / red sniper).
     */
    private fun drawWeaponVariant(canvas: Canvas) {
        // Accent stripe along the slide.
        stroke.color = weapon.accentColor
        stroke.strokeWidth = 5f
        canvas.drawLine(96f, 92f, 262f, 138f, stroke)

        when (weapon) {
            WeaponSpec.PISTOL -> Unit
            WeaponSpec.SMG -> {
                // Barrel extension + suppressor-ish muzzle.
                stroke.color = Color.rgb(40, 46, 56)
                stroke.strokeWidth = 20f
                canvas.drawLine(72f, 78f, 30f, 58f, stroke)
                stroke.color = Color.rgb(24, 27, 33)
                stroke.strokeWidth = 24f
                canvas.drawLine(38f, 62f, 24f, 55f, stroke)
                // Curved magazine sweeping forward from the grip.
                fill.color = Color.rgb(46, 52, 62)
                path.reset()
                canvas.drawPath(path.apply {
                    moveTo(246f, 210f)
                    quadTo(214f, 262f, 196f, 306f)
                    lineTo(232f, 316f)
                    quadTo(248f, 268f, 278f, 228f)
                    close()
                }, fill)
                // Stock behind the grip.
                fill.color = Color.rgb(34, 38, 46)
                path.reset()
                canvas.drawPath(path.apply {
                    moveTo(292f, 168f); lineTo(356f, 196f); lineTo(348f, 232f)
                    lineTo(300f, 214f); close()
                }, fill)
                // Top rail.
                stroke.color = Color.rgb(28, 32, 40)
                stroke.strokeWidth = 7f
                canvas.drawLine(120f, 76f, 252f, 112f, stroke)
            }
            WeaponSpec.SNIPER -> {
                // Long thin barrel.
                stroke.color = Color.rgb(36, 41, 50)
                stroke.strokeWidth = 11f
                canvas.drawLine(72f, 78f, 12f, 48f, stroke)
                // Muzzle brake.
                stroke.color = Color.rgb(20, 23, 29)
                stroke.strokeWidth = 17f
                canvas.drawLine(24f, 54f, 10f, 47f, stroke)
                // Scope: tube + objective bell + mounts, above the receiver.
                stroke.color = Color.rgb(22, 25, 32)
                stroke.strokeWidth = 17f
                canvas.drawLine(150f, 72f, 252f, 100f, stroke)
                fill.color = Color.rgb(16, 19, 25)
                canvas.drawCircle(148f, 71f, 15f, fill)
                fill.color = Color.rgb(64, 140, 180)
                canvas.drawCircle(144f, 68f, 7f, fill) // lens glint
                stroke.color = Color.rgb(22, 25, 32)
                stroke.strokeWidth = 8f
                canvas.drawLine(182f, 84f, 186f, 104f, stroke)
                canvas.drawLine(232f, 98f, 236f, 118f, stroke)
                // Bolt handle.
                stroke.strokeWidth = 7f
                canvas.drawLine(272f, 140f, 296f, 156f, stroke)
                fill.color = Color.rgb(28, 32, 40)
                canvas.drawCircle(298f, 158f, 9f, fill)
                // Extended stock.
                fill.color = Color.rgb(30, 34, 42)
                path.reset()
                canvas.drawPath(path.apply {
                    moveTo(288f, 160f); lineTo(372f, 200f); lineTo(360f, 244f)
                    lineTo(298f, 216f); close()
                }, fill)
            }
        }
    }

    private fun drawFingers(canvas: Canvas) {
        // Fingers wrapped around the front of the grip.
        fill.color = Color.rgb(206, 148, 104)
        for (i in 0..2) {
            if (i > 0) fill.color = Color.rgb(196 - i * 8, 138 - i * 7, 96 - i * 5)
            rect.set(236f + i * 6f, 196f + i * 24f, 292f + i * 5f, 222f + i * 23f)
            canvas.save()
            canvas.rotate(10f, rect.centerX(), rect.centerY())
            canvas.drawRoundRect(rect, 13f, 13f, fill)
            canvas.restore()
        }
        // Knuckle shading lines.
        stroke.color = Color.argb(90, 90, 50, 25)
        stroke.strokeWidth = 2.5f
        canvas.drawLine(258f, 198f, 262f, 220f, stroke)
        canvas.drawLine(264f, 222f, 268f, 244f, stroke)
        // Thumb along the frame, pointing forward.
        fill.color = Color.rgb(212, 154, 110)
        canvas.save()
        canvas.rotate(-16f, 268f, 178f)
        canvas.drawRoundRect(rect.apply { set(196f, 164f, 286f, 190f) }, 13f, 13f, fill)
        canvas.restore()
        // Index finger resting by the trigger guard.
        canvas.save()
        canvas.rotate(24f, 238f, 182f)
        canvas.drawRoundRect(rect.apply { set(206f, 170f, 262f, 192f) }, 11f, 11f, fill)
        canvas.restore()
    }

    private fun drawMuzzleFlash(canvas: Canvas, strength: Float) {
        val (cx, cy) = when (weapon) {
            WeaponSpec.PISTOL -> 58f to 80f
            WeaponSpec.SMG -> 26f to 58f
            WeaponSpec.SNIPER -> 14f to 46f
        }
        val r = 46f * strength + 10f
        // Star burst pointing up-left, away from the slide.
        fill.color = Color.argb((235 * strength).toInt(), 255, 196, 64)
        path.reset()
        canvas.drawPath(path.apply {
            moveTo(cx - r, cy - r * 0.55f)
            lineTo(cx - r * 0.25f, cy - r * 0.18f)
            lineTo(cx - r * 0.45f, cy - r)
            lineTo(cx + r * 0.05f, cy - r * 0.3f)
            lineTo(cx + r * 0.55f, cy - r * 0.7f)
            lineTo(cx + r * 0.3f, cy + r * 0.05f)
            lineTo(cx + r * 0.7f, cy + r * 0.45f)
            lineTo(cx, cy + r * 0.3f)
            lineTo(cx - r * 0.5f, cy + r * 0.8f)
            lineTo(cx - r * 0.3f, cy + r * 0.15f)
            close()
        }, fill)
        fill.color = Color.argb((255 * strength).toInt(), 255, 244, 200)
        canvas.drawCircle(cx, cy, 13f * strength + 4f, fill)
    }
}
