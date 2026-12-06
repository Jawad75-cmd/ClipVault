package com.clipvault.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.clipvault.android.data.StorageStats
import com.clipvault.android.util.Preferences

/** Local storage distribution; total stored bytes are 100%, not a device-wide disk quota. */
class StorageDonutView(context: Context, var stats: StorageStats, private val colors: IntArray) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 25f; strokeCap = Paint.Cap.BUTT }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = 44f; isFakeBoldText = true }
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(183, 174, 209); textAlign = Paint.Align.CENTER; textSize = 22f }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (230 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val isLight=Preferences.theme(context)=="light"
        text.color=if(isLight)0xFF21192F.toInt() else Color.WHITE
        sub.color=if(isLight)0xFF51445E.toInt() else 0xFFB7AED1.toInt()
        val diameter = minOf(width, height).toFloat()
        brush.strokeWidth = diameter * 0.105f
        val offset = brush.strokeWidth / 2f + 5f
        val left = (width - diameter) / 2f
        val top = (height - diameter) / 2f
        val bounds = RectF(left + offset, top + offset,
            left + diameter - offset, top + diameter - offset)
        val amounts = listOf(stats.textBytes, stats.pictureBytes, stats.fileBytes, stats.databaseBytes)
        var start = -90f
        val total = stats.total.coerceAtLeast(1L).toDouble()
        for ((index, bytes) in amounts.withIndex()) {
            val sweep = (bytes / total * 360.0).toFloat()
            if (sweep <= 0f) continue
            brush.color = colors[index]
            canvas.drawArc(bounds, start, sweep, false, brush)
            start += sweep
        }
        if (stats.total == 0L) { brush.color = if (isLight) 0xFFD8D0EA.toInt() else 0xFF454052.toInt(); canvas.drawArc(bounds, 0f, 360f, false, brush) }
        val cx = width / 2f
        val cy = height / 2f
        val label = when {
            stats.total >= 1024L * 1024 * 1024 -> "%.1f GB".format(stats.total / (1024.0 * 1024 * 1024))
            stats.total >= 1024L * 1024 -> "%.1f MB".format(stats.total / (1024.0 * 1024))
            stats.total >= 1024 -> "%.1f KB".format(stats.total / 1024.0)
            else -> "${stats.total} B"
        }
        canvas.drawText(label, cx, cy + text.textSize * 0.15f, text)
        canvas.drawText(if(Preferences.language(context)=="ar")"محفوظ محليًا" else "stored locally", cx, cy + 38f, sub)
    }
}
