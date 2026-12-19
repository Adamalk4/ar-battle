package com.arbattle.game.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.arbattle.game.render.SceneProjection
import kotlin.math.atan2

/**
 * Canvas overlay for everything the GL layer cannot label: opponent markers
 * with name + HP bar, loot markers with label + distance, and edge arrows
 * pointing at off-screen opponents (nearest one emphasised).
 *
 * This is also the opponent renderer in camera-only mode, where the GL
 * surface is gone. Projection math lives in GameManager; this view only
 * draws the latest [SceneProjection] snapshot. Paints/rect are reused.
 */
class OpponentOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(4f, 0f, 2f, Color.BLACK)
    }
    private val rect = RectF()
    private val arrowPath = android.graphics.Path()

    @Volatile
    private var projection = SceneProjection()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setProjection(next: SceneProjection) {
        projection = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val density = resources.displayMetrics.density
        val data = projection

        // Loot markers (under opponent markers).
        for (loot in data.loot) {
            if (!loot.onScreen) continue
            val color = when (loot.type) {
                "medkit" -> Color.rgb(46, 204, 113)
                "ammo" -> Color.rgb(255, 214, 64)
                else -> Color.rgb(0, 229, 255)
            }
            val r = (if (loot.aimed) 17f else 13f) * density
            fill.color = Color.argb(200, 10, 14, 20)
            canvas.drawCircle(loot.screenX, loot.screenY, r, fill)
            stroke.color = color
            stroke.strokeWidth = (if (loot.aimed) 3.5f else 2.5f) * density
            canvas.drawCircle(loot.screenX, loot.screenY, r, stroke)
            text.color = color
            text.textSize = 13f * density
            canvas.drawText(
                when (loot.type) {
                    "medkit" -> "+"
                    "ammo" -> "≡"
                    else -> "⌖"
                },
                loot.screenX, loot.screenY + 4.5f * density, text
            )
            text.color = Color.WHITE
            text.textSize = 11f * density
            canvas.drawText(
                "${loot.label} ${"%.0f".format(loot.distanceM)}m",
                loot.screenX, loot.screenY + r + 14f * density, text
            )
        }

        // Opponents: marker ring + name + HP bar when on screen.
        // VS teammates are blue with name + HP; enemies stay red.
        var nearestOffScreen: com.arbattle.game.render.ProjectedOpponent? = null
        for (opp in data.opponents) {
            if (!opp.onScreen) {
                // Edge arrows point at enemies only; teammates are in the HUD list.
                if (!opp.isTeammate &&
                    (nearestOffScreen == null || opp.distanceM < nearestOffScreen.distanceM)
                ) {
                    nearestOffScreen = opp
                }
                continue
            }
            // Big target circle matching the 0.60 m hit sphere; floored
            // at 36dp radius so far enemies stay clearly visible.
            val r = maxOf(opp.markerRadiusPx, 36f * density)
                .coerceAtMost(180f * density)
            val markerColor = if (opp.isTeammate) {
                Color.rgb(64, 156, 255)
            } else {
                Color.rgb(255, 59, 48)
            }
            // Translucent fill so the circle reads as a target zone.
            fill.color = Color.argb(
                52,
                Color.red(markerColor), Color.green(markerColor), Color.blue(markerColor)
            )
            canvas.drawCircle(opp.screenX, opp.screenY, r, fill)
            stroke.color = markerColor
            stroke.strokeWidth = 4f * density
            canvas.drawCircle(opp.screenX, opp.screenY, r, stroke)
            // HP arc just inside the ring (gold enemy / green teammate).
            stroke.color = if (opp.isTeammate) {
                Color.rgb(46, 230, 168)
            } else {
                Color.rgb(255, 209, 102)
            }
            stroke.strokeWidth = 5f * density
            val arcR = r - 7f * density
            rect.set(
                opp.screenX - arcR, opp.screenY - arcR,
                opp.screenX + arcR, opp.screenY + arcR
            )
            canvas.drawArc(
                rect, -90f,
                360f * opp.healthRatio.coerceIn(0f, 1f), false, stroke
            )
            // Headshot zone: gold dot in the upper part of the circle
            // (server: hit >0.22 m above centre of the 0.60 m sphere).
            val headY = opp.screenY - r * 0.58f
            val headR = r * 0.24f
            fill.color = Color.argb(90, 255, 209, 102)
            canvas.drawCircle(opp.screenX, headY, headR, fill)
            stroke.color = Color.rgb(255, 209, 102)
            stroke.strokeWidth = 3f * density
            canvas.drawCircle(opp.screenX, headY, headR, stroke)
            fill.color = Color.rgb(255, 209, 102)
            canvas.drawCircle(opp.screenX, headY, headR * 0.34f, fill)
            text.color = if (opp.isTeammate) Color.rgb(140, 200, 255) else Color.WHITE
            text.textSize = 12f * density
            canvas.drawText(
                "${opp.name} ${opp.health}HP ${"%.0f".format(opp.distanceM)}m",
                opp.screenX, opp.screenY - r - 16f * density, text
            )
            // HP bar.
            val barW = 52f * density
            val barH = 6f * density
            val left = opp.screenX - barW / 2f
            val top = opp.screenY - r - 12f * density
            fill.color = Color.argb(190, 0, 0, 0)
            rect.set(left, top, left + barW, top + barH)
            canvas.drawRoundRect(rect, 3f * density, 3f * density, fill)
            fill.color = when {
                opp.healthRatio > 0.5f -> Color.rgb(46, 204, 113)
                opp.healthRatio > 0.25f -> Color.rgb(255, 176, 32)
                else -> Color.rgb(255, 59, 48)
            }
            rect.set(left, top, left + barW * opp.healthRatio.coerceIn(0f, 1f), top + barH)
            canvas.drawRoundRect(rect, 3f * density, 3f * density, fill)
        }

        // Edge arrows for off-screen enemies; nearest is big/red, rest small.
        for (opp in data.opponents) {
            if (opp.onScreen || opp.isTeammate) continue
            val nearest = opp === nearestOffScreen
            drawEdgeArrow(canvas, opp.arrowDirX, opp.arrowDirY, nearest, density)
        }
    }

    private fun drawEdgeArrow(
        canvas: Canvas,
        dirX: Float,
        dirY: Float,
        nearest: Boolean,
        density: Float
    ) {
        val cx = width / 2f
        val cy = height / 2f
        val radiusX = width / 2f - 44f * density
        val radiusY = height / 2f - 44f * density
        // dir is a screen-space unit vector (x right, y down) from
        // GameManager: it carries pitch, so below-FOV enemies arrow down.
        val x = cx + dirX * radiusX
        val y = cy + dirY * radiusY
        val size = (if (nearest) 20f else 12f) * density
        canvas.save()
        canvas.translate(x, y)
        // Arrow path points up; rotate clockwise from up toward dir.
        canvas.rotate(Math.toDegrees(atan2(dirX, -dirY).toDouble()).toFloat())
        fill.color = if (nearest) Color.rgb(255, 59, 48) else Color.argb(190, 255, 120, 110)
        arrowPath.reset()
        val path = arrowPath.apply {
            moveTo(0f, -size)
            lineTo(size * 0.75f, size * 0.8f)
            lineTo(0f, size * 0.35f)
            lineTo(-size * 0.75f, size * 0.8f)
            close()
        }
        canvas.drawPath(path, fill)
        canvas.restore()
    }
}
