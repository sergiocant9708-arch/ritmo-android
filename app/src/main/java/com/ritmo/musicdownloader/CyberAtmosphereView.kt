package com.ritmo.musicdownloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Lightweight 60fps futuristic ambient atmosphere:
 * - Breathing dual nebula orbs (electric cyan & ultraviolet)
 * - Subtle perspective synth horizon grid fading smoothly into void obsidian
 * - Rising luminous data-plasma particles with depth parallax
 * Auto-pauses when the window is not visible to protect battery life.
 */
class CyberAtmosphereView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class Particle(
        var x: Float,
        var y: Float,
        val radius: Float,
        val speedY: Float,
        val driftAmp: Float,
        val driftFreq: Float,
        val phase: Float,
        val alpha: Int,
        val tintType: Int // 0 = cyan, 1 = violet, 2 = magenta
    )

    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val particles = mutableListOf<Particle>()
    private var cyanOrbShader: RadialGradient? = null
    private var violetOrbShader: RadialGradient? = null
    private var lastFrameMs = 0L
    private var elapsedSec = 0f
    private var fxEnabled = true
    private var boostActive = false
    private var isVisibleOnScreen = true

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setFxEnabled(enabled: Boolean) {
        fxEnabled = enabled
        visibility = if (enabled) VISIBLE else GONE
        if (enabled && isVisibleOnScreen) {
            lastFrameMs = 0L
            postInvalidateOnAnimation()
        }
    }

    fun setBoostActive(active: Boolean) {
        boostActive = active
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val density = resources.displayMetrics.density
        cyanOrbShader = RadialGradient(
            w * 0.14f,
            h * 0.08f,
            w * 0.72f,
            intArrayOf(
                Color.argb(66, 0, 229, 255),
                Color.argb(20, 0, 140, 255),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )

        violetOrbShader = RadialGradient(
            w * 0.90f,
            h * 0.16f,
            w * 0.68f,
            intArrayOf(
                Color.argb(64, 139, 92, 246),
                Color.argb(24, 236, 72, 153),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )

        particles.clear()
        val count = 36
        repeat(count) { i ->
            val depth = Random.nextFloat()
            val tint = when {
                i % 7 == 0 -> 2 // magenta accent spark
                i % 3 == 0 -> 1 // ultraviolet
                else -> 0       // electric cyan
            }
            particles.add(
                Particle(
                    x = Random.nextFloat() * w,
                    y = Random.nextFloat() * h,
                    radius = (0.9f + depth * 2.1f) * density,
                    speedY = (14f + depth * 32f) * density,
                    driftAmp = (6f + Random.nextFloat() * 14f) * density,
                    driftFreq = 0.4f + Random.nextFloat() * 0.8f,
                    phase = Random.nextFloat() * 6.283f,
                    alpha = 40 + (depth * 115).toInt(),
                    tintType = tint
                )
            )
        }

        lastFrameMs = 0L
        if (fxEnabled && isVisibleOnScreen) {
            postInvalidateOnAnimation()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isVisibleOnScreen = (visibility == VISIBLE)
        if (isVisibleOnScreen && fxEnabled) {
            lastFrameMs = 0L
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!fxEnabled || width <= 0 || height <= 0) return

        val now = System.currentTimeMillis()
        val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 50L) / 1000f)
        lastFrameMs = now
        val speedFactor = if (boostActive) 2.1f else 1f
        elapsedSec += dt * speedFactor

        val w = width.toFloat()
        val h = height.toFloat()
        val density = resources.displayMetrics.density

        // 1. Breathing cosmic nebula orbs
        val pulseA = 0.80f + 0.20f * sin(elapsedSec * 0.55f)
        val pulseB = 0.80f + 0.20f * cos(elapsedSec * 0.45f)
        cyanOrbShader?.let {
            glowPaint.shader = it
            glowPaint.alpha = (pulseA * (if (boostActive) 240 else 190)).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, w, h * 0.65f, glowPaint)
        }
        violetOrbShader?.let {
            glowPaint.shader = it
            glowPaint.alpha = (pulseB * (if (boostActive) 235 else 185)).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, w, h * 0.70f, glowPaint)
        }
        glowPaint.shader = null
        glowPaint.alpha = 255

        // 2. Subtle top architectural cyber grid
        gridPaint.strokeWidth = 0.75f * density
        val step = 36f * density
        val topGridHeight = h * 0.24f
        var x = 0f
        while (x <= w) {
            gridPaint.color = Color.argb(18, 0, 229, 255)
            canvas.drawLine(x, 0f, x, topGridHeight, gridPaint)
            x += step
        }
        var y = 0f
        while (y <= topGridHeight) {
            val fade = 1f - (y / topGridHeight)
            gridPaint.color = Color.argb((fade * 24).toInt(), 110, 225, 255)
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += step
        }

        // 3. Subtle perspective synth-horizon grid along bottom edge
        val horizonY = h * 0.83f
        val rows = 5
        for (i in 1..rows) {
            val t = i.toFloat() / rows
            val lineY = horizonY + (h - horizonY) * (t * t)
            gridPaint.color = Color.argb((t * (if (boostActive) 44 else 28)).toInt(), 139, 92, 246)
            canvas.drawLine(0f, lineY, w, lineY, gridPaint)
        }
        val vanishX = w * 0.5f
        for (k in -4..4) {
            val bottomX = vanishX + k * (w * 0.24f)
            gridPaint.color = Color.argb(if (boostActive) 28 else 16, 0, 229, 255)
            canvas.drawLine(vanishX + k * (w * 0.04f), horizonY, bottomX, h, gridPaint)
        }

        // 4. Rising luminous plasma particles
        for (p in particles) {
            p.y -= p.speedY * dt * speedFactor
            if (p.y < -p.radius * 3f) {
                p.y = h + p.radius * 3f
                p.x = Random.nextFloat() * w
            }
            val drawX = p.x + sin(elapsedSec * p.driftFreq + p.phase) * p.driftAmp
            val twinkle = (0.72f + 0.28f * sin(elapsedSec * 2.2f + p.phase))
            val a = (p.alpha * twinkle * (if (boostActive) 1.25f else 1f)).toInt().coerceIn(0, 220)
            val rgb = when (p.tintType) {
                1 -> Triple(139, 92, 246)
                2 -> Triple(236, 72, 153)
                else -> Triple(0, 229, 255)
            }
            // Soft outer halo
            particlePaint.color = Color.argb((a * 0.28f).toInt(), rgb.first, rgb.second, rgb.third)
            canvas.drawCircle(drawX, p.y, p.radius * 2.4f, particlePaint)
            // Crisp bright core
            particlePaint.color = Color.argb(a, rgb.first, rgb.second, rgb.third)
            canvas.drawCircle(drawX, p.y, p.radius, particlePaint)
        }

        if (isVisibleOnScreen && fxEnabled) {
            postInvalidateOnAnimation()
        }
    }
}
