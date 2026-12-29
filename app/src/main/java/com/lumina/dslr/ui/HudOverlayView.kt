package com.lumina.dslr.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.lumina.dslr.model.BokehMode
import com.lumina.dslr.model.GridMode
import kotlin.math.min

/**
 * Draws DSLR viewfinder overlays on top of the live GPU camera preview:
 * - Rule of Thirds / Golden Ratio / Crosshair composition grid
 * - Electronic Horizon Level (turns emerald green when perfectly level)
 * - Tap-to-Focus DSLR bracket reticle with AF/AE lock badge
 * - Subtle Bokeh focus zone guide when adjusting aperture/focus point
 */
class HudOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var gridMode: GridMode = GridMode.THIRDS
        set(value) {
            field = value
            invalidate()
        }

    var showHorizonLevel: Boolean = true
    var rollDeg: Float = 0f
    var isLevel: Boolean = false
    var stability: Float = 1f

    // Focus reticle state
    private var focusX = -1f
    private var focusY = -1f
    private var focusScale = 1f
    private var focusVisible = false
    private var focusLocked = false
    private var focusSuccess = true
    private var hideFocusRunnable: Runnable? = null

    // Bokeh guide
    var showBokehGuide: Boolean = false
    var bokehMode: BokehMode = BokehMode.OFF
    var focusCenterX: Float = 0.5f
    var focusCenterY: Float = 0.45f
    var focusRadius: Float = 0.26f

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 255, 255, 255)
        strokeWidth = 1.4f
        style = Paint.Style.STROKE
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 245, 166, 35)
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }

    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5A623")
        strokeWidth = 3.5f
        style = Paint.Style.STROKE
    }

    private val reticleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5A623")
        textSize = 26f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val bokehGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 245, 166, 35)
        strokeWidth = 2.2f
        style = Paint.Style.STROKE
    }

    private val ovalRect = RectF()

    fun updateHorizon(roll: Float, level: Boolean, stabilityScore: Float) {
        this.rollDeg = roll
        this.isLevel = level
        this.stability = stabilityScore
        invalidate()
    }

    fun showFocusReticle(px: Float, py: Float, locked: Boolean, success: Boolean = true) {
        focusX = px
        focusY = py
        focusLocked = locked
        focusSuccess = success
        focusVisible = true
        focusScale = 1.28f
        hideFocusRunnable?.let { removeCallbacks(it) }
        animateFocusShrink()
        val delay = if (locked) 3200L else 1800L
        hideFocusRunnable = Runnable {
            if (!focusLocked) {
                focusVisible = false
                invalidate()
            }
        }
        postDelayed(hideFocusRunnable, delay)
    }

    fun clearFocusLock() {
        focusLocked = false
        focusVisible = false
        invalidate()
    }

    private fun animateFocusShrink() {
        if (focusScale > 1.0f) {
            focusScale = (focusScale - 0.08f).coerceAtLeast(1.0f)
            invalidate()
            postDelayed({ animateFocusShrink() }, 16L)
        } else {
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Composition Grid
        when (gridMode) {
            GridMode.THIRDS -> {
                canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
                canvas.drawLine(w * 2f / 3f, 0f, w * 2f / 3f, h, gridPaint)
                canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
                canvas.drawLine(0f, h * 2f / 3f, w, h * 2f / 3f, gridPaint)
            }
            GridMode.GOLDEN -> {
                val p1 = 0.382f
                val p2 = 0.618f
                canvas.drawLine(w * p1, 0f, w * p1, h, gridPaint)
                canvas.drawLine(w * p2, 0f, w * p2, h, gridPaint)
                canvas.drawLine(0f, h * p1, w, h * p1, gridPaint)
                canvas.drawLine(0f, h * p2, w, h * p2, gridPaint)
            }
            GridMode.CROSSHAIR -> {
                val cx = w / 2f
                val cy = h / 2f
                val r = 24f
                canvas.drawLine(cx - r, cy, cx + r, cy, gridPaint)
                canvas.drawLine(cx, cy - r, cx, cy + r, gridPaint)
            }
            GridMode.OFF -> Unit
        }

        // 2. Subtle Bokeh Focus Plane Guide (only while Bokeh drawer is open)
        if (showBokehGuide && bokehMode != BokehMode.OFF) {
            val cx = focusCenterX * w
            val cy = focusCenterY * h
            val minDim = min(w, h)
            if (bokehMode == BokehMode.TILT_SHIFT) {
                val halfBand = focusRadius * 0.55f * h
                canvas.drawLine(0f, cy - halfBand, w, cy - halfBand, bokehGuidePaint)
                canvas.drawLine(0f, cy + halfBand, w, cy + halfBand, bokehGuidePaint)
            } else {
                val rx = focusRadius * 0.85f * minDim
                val ry = rx * 1.15f
                ovalRect.set(cx - rx, cy - ry, cx + rx, cy + ry)
                canvas.drawOval(ovalRect, bokehGuidePaint)
            }
        }

        // 3. Electronic Horizon Level
        if (showHorizonLevel) {
            val cx = w / 2f
            val cy = h / 2f
            val lineHalf = min(w, h) * 0.14f
            val gap = 22f

            // Fixed reference ticks
            levelPaint.color = Color.argb(110, 255, 255, 255)
            levelPaint.strokeWidth = 2f
            canvas.drawLine(cx - lineHalf - 16f, cy, cx - lineHalf - 4f, cy, levelPaint)
            canvas.drawLine(cx + lineHalf + 4f, cy, cx + lineHalf + 16f, cy, levelPaint)

            // Rotating horizon line
            levelPaint.color = if (isLevel) {
                Color.parseColor("#22C55E")
            } else {
                Color.argb(180, 245, 166, 35)
            }
            levelPaint.strokeWidth = if (isLevel) 3.6f else 2.4f
            canvas.save()
            canvas.rotate(-rollDeg.coerceIn(-45f, 45f), cx, cy)
            canvas.drawLine(cx - lineHalf, cy, cx - gap, cy, levelPaint)
            canvas.drawLine(cx + gap, cy, cx + lineHalf, cy, levelPaint)
            if (isLevel) {
                canvas.drawCircle(cx, cy, 4f, levelPaint)
            }
            canvas.restore()
        }

        // 4. Tap-to-Focus DSLR Reticle
        if (focusVisible && focusX >= 0f && focusY >= 0f) {
            val half = 54f * focusScale
            val corner = 18f * focusScale
            val col = when {
                focusLocked -> Color.parseColor("#F5A623")
                focusSuccess -> Color.parseColor("#22C55E")
                else -> Color.parseColor("#EF4444")
            }
            reticlePaint.color = col
            val l = focusX - half
            val t = focusY - half
            val r = focusX + half
            val b = focusY + half

            // Top-left
            canvas.drawLine(l, t, l + corner, t, reticlePaint)
            canvas.drawLine(l, t, l, t + corner, reticlePaint)
            // Top-right
            canvas.drawLine(r, t, r - corner, t, reticlePaint)
            canvas.drawLine(r, t, r, t + corner, reticlePaint)
            // Bottom-left
            canvas.drawLine(l, b, l + corner, b, reticlePaint)
            canvas.drawLine(l, b, l, b - corner, reticlePaint)
            // Bottom-right
            canvas.drawLine(r, b, r - corner, b, reticlePaint)
            canvas.drawLine(r, b, r, b - corner, reticlePaint)

            if (focusLocked) {
                reticleTextPaint.color = col
                canvas.drawText("AF/AE LOCK", focusX, t - 12f, reticleTextPaint)
            }
        }
    }
}
