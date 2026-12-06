package com.clipvault.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

internal class RefreshDial(context: Context, private val accent: Int, private val track: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bounds = RectF()
    private var progress = 0f
    private var phase = -1f

    fun show(progress: Float, phase: Float = -1f) {
        this.progress = progress
        this.phase = phase
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        val margin = size * .16f
        bounds.set(width / 2f - size / 2 + margin, height / 2f - size / 2 + margin,
            width / 2f + size / 2 - margin, height / 2f + size / 2 - margin)
        paint.strokeWidth = size * .075f
        paint.color = track
        canvas.drawArc(bounds, 0f, 360f, false, paint)
        paint.color = accent
        if (phase >= 0f) {
            val sweep = 88f + 84f * kotlin.math.sin(Math.PI * phase).toFloat()
            canvas.drawArc(bounds, phase * 360f - 90f, sweep, false, paint)
        } else if (progress > 0f) {
            canvas.drawArc(bounds, -90f, progress * 360f, false, paint)
        }
    }
}
