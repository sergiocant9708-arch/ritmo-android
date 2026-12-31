package com.ritmo.musicdownloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Live holographic audio waveform + micro equalizer bar along the top edge.
 * Gently breathes in standby and shifts into high-energy overdrive while downloading.
 */
class SpectrumWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val pathPrimary = Path()
    private val pathSecondary = Path()
    private var primaryShader: LinearGradient? = null
    private var secondaryShader: LinearGradient? = null
    private var lastFrameMs = 0L
    private var phase = 0f
    private var isActive = false
    private var energy = 0f // smoothly interpolated 0..1
    private var isVisibleOnScreen = true

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setActive(active: Boolean) {
        isActive = active
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        primaryShader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(
                Color.argb(40, 0, 229, 255),
                Color.argb(235, 0, 229, 255),
                Color.argb(245, 139, 92, 246),
                Color.argb(235, 236, 72, 153),
                Color.argb(40, 236, 72, 153)
            ),
            floatArrayOf(0f, 0.22f, 0.52f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )

        secondaryShader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(145, 139, 92, 246),
                Color.argb(150, 0, 229, 255),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.35f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )

        lastFrameMs = 0L
        if (isVisibleOnScreen) {
            postInvalidateOnAnimation()
        }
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
        val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 50L) / 1000f)
        lastFrameMs = now

        val targetEnergy = if (isActive) 1f else 0f
        energy += (targetEnergy - energy) * (dt * 4.5f).coerceIn(0f, 1f)
        val speed = 1.6f + energy * 3.4f
        phase += dt * speed

        val w = width.toFloat()
        val h = height.toFloat()
        val density = resources.displayMetrics.density
        val midY = h * 0.58f

        // 1. Subtle micro equalizer spectrum bars
        val barCount = 34
        val slot = w / barCount
        val barWidth = (slot * 0.38f).coerceAtLeast(1.6f * density)
        for (i in 0 until barCount) {
            val norm = i.toFloat() / (barCount - 1)
            val envelope = sin(norm * Math.PI).toFloat()
            val harmonic = abs(
                sin(phase * 1.45f + i * 0.48f) * 0.65f +
                    cos(phase * 0.9f - i * 0.27f) * 0.35f
            )
            val maxBarH = h * (0.22f + energy * 0.50f)
            val barH = (2f * density) + maxBarH * envelope * harmonic
            val cx = i * slot + slot * 0.5f

            val r = (0 + (236 * norm)).toInt()
            val g = (229 - (157 * norm)).toInt()
            val b = (255 - (102 * norm)).toInt()
            barPaint.color = Color.argb((38 + (energy * 95) + envelope * 35).toInt().coerceIn(0, 185), r, g, b)
            canvas.drawRoundRect(
                cx - barWidth * 0.5f,
                midY - barH * 0.5f,
                cx + barWidth * 0.5f,
                midY + barH * 0.5f,
                barWidth * 0.5f,
                barWidth * 0.5f,
                barPaint
            )
        }

        // 2. Dual holographic sine ribbons
        pathPrimary.reset()
        pathSecondary.reset()
        val steps = 64
        val ampA = h * (0.14f + energy * 0.19f)
        val ampB = h * (0.10f + energy * 0.15f)
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = t * w
            val env = sin(t * Math.PI).toFloat()
            val y1 = midY + sin(t * 14f - phase * 1.8f) * ampA * env
            val y2 = midY + sin(t * 10f + phase * 1.3f + 1.2f) * ampB * env
            if (i == 0) {
                pathPrimary.moveTo(x, y1)
                pathSecondary.moveTo(x, y2)
            } else {
                pathPrimary.lineTo(x, y1)
                pathSecondary.lineTo(x, y2)
            }
        }

        // Soft outer glow under primary wave
        wavePaint.shader = primaryShader
        wavePaint.strokeWidth = (4.6f + energy * 2.4f) * density
        wavePaint.alpha = (55 + energy * 55).toInt()
        canvas.drawPath(pathPrimary, wavePaint)

        // Secondary ultraviolet ribbon
        wavePaint.shader = secondaryShader
        wavePaint.strokeWidth = 1.4f * density
        wavePaint.alpha = 180
        canvas.drawPath(pathSecondary, wavePaint)

        // Sharp neon core line
        wavePaint.shader = primaryShader
        wavePaint.strokeWidth = 1.8f * density
        wavePaint.alpha = 245
        canvas.drawPath(pathPrimary, wavePaint)

        // 3. Laser hairline scan beam at very top edge
        beamPaint.shader = primaryShader
        beamPaint.strokeWidth = 1.5f * density
        beamPaint.alpha = (120 + energy * 110).toInt()
        canvas.drawLine(0f, 1f * density, w, 1f * density, beamPaint)

        if (isVisibleOnScreen) {
            postInvalidateOnAnimation()
        }
    }
}
