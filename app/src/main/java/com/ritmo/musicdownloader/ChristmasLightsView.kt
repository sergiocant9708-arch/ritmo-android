package com.ritmo.musicdownloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * Subtle twinkling Christmas fairy-light garland draped along the top edge.
 */
class ChristmasLightsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val wirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 38, 62, 50)
        style = Paint.Style.STROKE
    }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 52, 44)
        style = Paint.Style.FILL
    }
    private val bulbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wirePath = Path()

    private val palette = intArrayOf(
        Color.rgb(245, 196, 81),  // champagne gold
        Color.rgb(225, 29, 72),   // cranberry ruby
        Color.rgb(34, 197, 94),   // pine emerald
        Color.rgb(254, 240, 199), // warm fairy white
        Color.rgb(56, 189, 248)   // soft winter ice
    )

    private var elapsedSec = 0f
    private var lastFrameMs = 0L
    private var isVisibleOnScreen = true

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isVisibleOnScreen = (visibility == VISIBLE)
        if (isVisibleOnScreen) {
            lastFrameMs = 0L
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return

        val now = System.currentTimeMillis()
        val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 60L) / 1000f)
        lastFrameMs = now
        elapsedSec += dt

        val density = resources.displayMetrics.density
        wirePaint.strokeWidth = 1.6f * density

        val w = width.toFloat()
        val topY = 4f * density
        val sag = 12f * density
        val bulbCount = 11

        wirePath.reset()
        wirePath.moveTo(-4f * density, topY)
        val midY = topY + sag * 1.4f
        wirePath.quadTo(w * 0.25f, midY, w * 0.5f, topY + sag * 0.55f)
        wirePath.quadTo(w * 0.75f, midY, w + 4f * density, topY)
        canvas.drawPath(wirePath, wirePaint)

        for (i in 0 until bulbCount) {
            val t = (i + 0.5f) / bulbCount.toFloat()
            val x = t * w
            val y = evalWireY(t, topY, sag)
            val color = palette[i % palette.size]
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)

            val twinkle = 0.58f + 0.42f * sin((elapsedSec * 2.1f + i * 1.15f).toDouble()).toFloat()
            val glowRadius = (13f + 5f * twinkle) * density

            // Soft radial halo
            glowPaint.shader = RadialGradient(
                x, y + 4.5f * density, glowRadius,
                intArrayOf(
                    Color.argb((120 * twinkle).toInt(), r, g, b),
                    Color.argb(0, r, g, b)
                ),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(x, y + 4.5f * density, glowRadius, glowPaint)

            // Tiny socket cap
            canvas.drawRect(
                x - 2f * density,
                y - 1f * density,
                x + 2f * density,
                y + 2.5f * density,
                capPaint
            )

            // Glowing bulb teardrop
            bulbPaint.color = Color.argb((185 + 70 * twinkle).toInt().coerceIn(0, 255), r, g, b)
            canvas.drawCircle(x, y + 4.8f * density, 3.3f * density, bulbPaint)

            // Tiny white core sparkle
            bulbPaint.color = Color.argb((150 * twinkle).toInt(), 255, 255, 255)
            canvas.drawCircle(x - 0.8f * density, y + 3.9f * density, 1.1f * density, bulbPaint)
        }

        if (isVisibleOnScreen) {
            postInvalidateDelayed(33L)
        }
    }

    private fun evalWireY(t: Float, topY: Float, sag: Float): Float {
        // Piecewise quadratic bezier approximation matching wirePath
        val localT = if (t <= 0.5f) t * 2f else (t - 0.5f) * 2f
        val inv = 1f - localT
        val p0 = if (t <= 0.5f) topY else topY + sag * 0.55f
        val p1 = topY + sag * 1.4f
        val p2 = if (t <= 0.5f) topY + sag * 0.55f else topY
        return inv * inv * p0 + 2f * inv * localT * p1 + localT * localT * p2
    }

    @Suppress("unused")
    private fun unusedPiRef() = PI
}
