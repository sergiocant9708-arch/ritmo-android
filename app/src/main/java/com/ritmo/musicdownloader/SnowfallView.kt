package com.ritmo.musicdownloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin
import kotlin.random.Random

/**
 * Lightweight 60fps falling snow overlay for the Christmas edition.
 * Pauses automatically when the window is not visible to save battery.
 */
class SnowfallView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class Flake(
        var x: Float,
        var y: Float,
        val radius: Float,
        val speedY: Float,
        val driftAmp: Float,
        val driftFreq: Float,
        val phase: Float,
        val alpha: Int,
        val isGoldSparkle: Boolean
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val flakes = mutableListOf<Flake>()
    private var lastFrameMs = 0L
    private var elapsedSec = 0f
    private var snowEnabled = true
    private var isVisibleOnScreen = true

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setSnowEnabled(enabled: Boolean) {
        snowEnabled = enabled
        visibility = if (enabled) VISIBLE else GONE
        if (enabled && isVisibleOnScreen) {
            lastFrameMs = 0L
            postInvalidateOnAnimation()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        flakes.clear()
        val density = resources.displayMetrics.density
        val count = 42
        repeat(count) { i ->
            val depth = Random.nextFloat() // 0 = far/small, 1 = close/larger
            val radius = (1.1f + depth * 2.5f) * density
            val speed = (16f + depth * 32f) * density
            val isGold = i % 9 == 0 // subtle warm champagne sparkles among snow
            flakes.add(
                Flake(
                    x = Random.nextFloat() * w,
                    y = Random.nextFloat() * h,
                    radius = radius,
                    speedY = speed,
                    driftAmp = (8f + Random.nextFloat() * 14f) * density,
                    driftFreq = 0.5f + Random.nextFloat() * 0.9f,
                    phase = Random.nextFloat() * 6.283f,
                    alpha = if (isGold) (70 + (depth * 95).toInt()) else (45 + (depth * 115).toInt()),
                    isGoldSparkle = isGold
                )
            )
        }
        lastFrameMs = 0L
        if (snowEnabled && isVisibleOnScreen) {
            postInvalidateOnAnimation()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isVisibleOnScreen = (visibility == VISIBLE)
        if (isVisibleOnScreen && snowEnabled) {
            lastFrameMs = 0L
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!snowEnabled || width <= 0 || height <= 0 || flakes.isEmpty()) return

        val now = System.currentTimeMillis()
        val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 50L) / 1000f)
        lastFrameMs = now
        elapsedSec += dt

        val w = width.toFloat()
        val h = height.toFloat()

        for (flake in flakes) {
            flake.y += flake.speedY * dt
            if (flake.y > h + flake.radius * 2f) {
                flake.y = -flake.radius * 2f
                flake.x = Random.nextFloat() * w
            }
            val drawX = flake.x + sin(elapsedSec * flake.driftFreq + flake.phase) * flake.driftAmp
            paint.color = if (flake.isGoldSparkle) {
                Color.argb(flake.alpha, 245, 196, 81) // champagne gold sparkle
            } else {
                Color.argb(flake.alpha, 244, 249, 255) // crisp soft snow
            }
            canvas.drawCircle(drawX, flake.y, flake.radius, paint)
        }

        if (isVisibleOnScreen && snowEnabled) {
            postInvalidateOnAnimation()
        }
    }
}
