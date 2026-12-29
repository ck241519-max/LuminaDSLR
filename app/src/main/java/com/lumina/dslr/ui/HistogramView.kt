package com.lumina.dslr.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Compact mirrorless-style live RGB + Luminance histogram view.
 */
class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var lumBins = IntArray(32)
    private var rBins = IntArray(32)
    private var gBins = IntArray(32)
    private var bBins = IntArray(32)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 12, 14, 19)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 255, 255, 255)
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
    }
    private val lumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 248, 250, 252)
        style = Paint.Style.FILL
    }
    private val rPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 239, 68, 68)
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }
    private val gPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 34, 197, 94)
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }
    private val bPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 56, 189, 248)
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val path = Path()

    fun update(lum: IntArray, r: IntArray, g: IntArray, b: IntArray) {
        lumBins = lum
        rBins = r
        gBins = g
        bBins = b
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRoundRect(0f, 0f, w, h, 10f, 10f, bgPaint)
        canvas.drawRoundRect(0f, 0f, w, h, 10f, 10f, borderPaint)

        val bins = lumBins.size
        if (bins < 2) return
        var maxVal = 1
        for (i in 0 until bins) {
            maxVal = max(maxVal, max(lumBins[i], max(rBins[i], max(gBins[i], bBins[i]))))
        }

        val padX = 6f
        val padY = 6f
        val drawW = w - padX * 2f
        val drawH = h - padY * 2f
        val step = drawW / (bins - 1)

        // Luminance fill
        path.reset()
        path.moveTo(padX, h - padY)
        for (i in 0 until bins) {
            val y = h - padY - (lumBins[i].toFloat() / maxVal) * drawH
            path.lineTo(padX + i * step, y)
        }
        path.lineTo(padX + drawW, h - padY)
        path.close()
        canvas.drawPath(path, lumPaint)

        drawChannel(canvas, rBins, rPaint, padX, padY, h, drawH, step, maxVal)
        drawChannel(canvas, gBins, gPaint, padX, padY, h, drawH, step, maxVal)
        drawChannel(canvas, bBins, bPaint, padX, padY, h, drawH, step, maxVal)
    }

    private fun drawChannel(
        canvas: Canvas,
        data: IntArray,
        paint: Paint,
        padX: Float,
        padY: Float,
        h: Float,
        drawH: Float,
        step: Float,
        maxVal: Int
    ) {
        path.reset()
        for (i in data.indices) {
            val x = padX + i * step
            val y = h - padY - (data[i].toFloat() / maxVal) * drawH
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
    }
}
