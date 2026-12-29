package com.lumina.dslr.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Tactile DSLR shutter button with outer metallic ring, stability lock arc,
 * and capture animation feedback.
 */
class ShutterButtonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var stability: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    var isCapturing: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var pressedState = false
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 5f
        style = Paint.Style.STROKE
    }
    private val stabilityArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22C55E")
        strokeWidth = 5.5f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        style = Paint.Style.FILL
    }
    private val arcRect = RectF()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                pressedState = true
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pressedState = false
                invalidate()
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val outerR = min(cx, cy) - 6f

        ringPaint.color = Color.argb(120, 255, 255, 255)
        canvas.drawCircle(cx, cy, outerR, ringPaint)

        // Stability arc ring around shutter
        stabilityArcPaint.color = when {
            isCapturing -> Color.parseColor("#F5A623")
            stability >= 0.72f -> Color.parseColor("#22C55E")
            stability >= 0.45f -> Color.parseColor("#F5A623")
            else -> Color.parseColor("#EF4444")
        }
        arcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
        val sweep = if (isCapturing) 360f else (stability * 360f)
        canvas.drawArc(arcRect, -90f, sweep, false, stabilityArcPaint)

        val coreR = outerR * (if (pressedState) 0.72f else if (isCapturing) 0.66f else 0.80f)
        corePaint.color = if (isCapturing) Color.parseColor("#F5A623") else Color.parseColor("#F8FAFC")
        canvas.drawCircle(cx, cy, coreR, corePaint)
    }
}
