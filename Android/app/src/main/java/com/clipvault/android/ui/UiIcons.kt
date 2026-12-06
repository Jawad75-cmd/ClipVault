package com.clipvault.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Lightweight, scalable outline icons. All icons drawn here are original vector primitives. */
class UiIcons(context: Context, private val name: String, var tint: Int = Color.WHITE, private val glyphScale: Float = .56f) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.9f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = minOf(width, height) * glyphScale / 24f
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(s, s)
        canvas.translate(-12f, -12f)
        pen.color = tint
        fun line(vararg xy: Float) { val p = Path(); p.moveTo(xy[0],xy[1]); var i=2; while(i+1<xy.size){p.lineTo(xy[i],xy[i+1]);i+=2};canvas.drawPath(p,pen) }
        fun rect(l: Float,t: Float,r: Float,b: Float,rad: Float=0f) = canvas.drawRoundRect(l,t,r,b,rad,rad,pen)
        fun circle(x:Float,y:Float,r:Float)=canvas.drawCircle(x,y,r,pen)
        when(name) {
            "chevron-down" -> line(6f,9f,12f,15f,18f,9f)
            "status-complete", "status-failed" -> {
                pen.style = Paint.Style.FILL
                circle(12f,12f,10f)
                pen.style = Paint.Style.STROKE
                pen.color = Color.WHITE
                if (name == "status-complete") line(7f,12f,10.5f,15.5f,17f,8.5f)
                else { line(8f,8f,16f,16f); line(16f,8f,8f,16f) }
                pen.color = tint
            }
            "status-cancelled" -> { circle(12f,12f,9f); line(6f,18f,18f,6f) }
            "filter" -> { line(4f,6f,20f,6f);line(7f,12f,17f,12f);line(10f,18f,14f,18f) }
            "text" -> { line(4f,6f,20f,6f);line(4f,12f,20f,12f);line(4f,18f,15f,18f) }
            "picture" -> { rect(3f,4f,21f,20f,2f);circle(8f,9f,1.3f);line(4f,18f,10f,12f,13f,15f,16f,12f,21f,17f) }
            "file" -> { line(6f,2f,15f,2f,20f,7f,20f,22f,6f,22f,6f,2f);line(15f,2f,15f,7f,20f,7f);line(9f,13f,17f,13f);line(9f,17f,15f,17f) }
            "folder" -> { line(2f,5f,9f,5f,12f,8f,22f,8f,22f,21f,2f,21f,2f,5f);line(2f,10f,22f,10f) }
            "download" -> {line(12f,2f,12f,17f);line(6f,11f,12f,17f,18f,11f);line(4f,19f,4f,22f,20f,22f,20f,19f)}
            "up" -> { line(12f,20f,12f,4f);line(5f,11f,12f,4f,19f,11f) }
            "down" -> { line(12f,4f,12f,20f);line(5f,13f,12f,20f,19f,13f) }
            "trash" -> { line(4f,7f,20f,7f);line(9f,7f,9f,4f,15f,4f,15f,7f);line(6f,7f,7f,21f,17f,21f,18f,7f);line(10f,11f,10f,17f);line(14f,11f,14f,17f) }
            "database" -> {
                canvas.drawOval(4f, 3f, 20f, 9f, pen)
                line(4f,6f,4f,18f); line(20f,6f,20f,18f)
                canvas.drawArc(4f, 9f, 20f, 15f, 0f, 180f, false, pen)
                canvas.drawArc(4f, 15f, 20f, 21f, 0f, 180f, false, pen)
            }
            "info" -> { circle(12f,12f,9f); line(12f,7f,12f,12f); circle(12f,16f,.6f) }
            "settings" -> {
                val gear = Path().apply {
                    fillType = Path.FillType.EVEN_ODD
                    for (tooth in 0 until 8) {
                        for ((step, radius) in listOf(-.50 to 8.1, -.27 to 8.1, -.20 to 10.4,
                            .20 to 10.4, .27 to 8.1, .50 to 8.1)) {
                            val angle = (tooth + step) * Math.PI / 4
                            val x = 12f + (kotlin.math.cos(angle) * radius).toFloat()
                            val y = 12f + (kotlin.math.sin(angle) * radius).toFloat()
                            if (isEmpty) moveTo(x, y) else lineTo(x, y)
                        }
                    }
                    close()
                    addCircle(12f, 12f, 3.6f, Path.Direction.CW)
                }
                pen.style = Paint.Style.FILL
                canvas.drawPath(gear, pen)
                pen.style = Paint.Style.STROKE
            }
            "phone" -> { rect(6f,2f,18f,22f,2f); line(10f,19f,14f,19f) }
            "laptop" -> { rect(4f,3f,20f,16f,2f); line(4f,16f,2f,20f,22f,20f,20f,16f) }
            "desktop" -> { rect(2f,3f,22f,16f,2f); line(12f,16f,12f,21f); line(7f,21f,17f,21f) }
            "search" -> { circle(10.5f,10.5f,6.5f);line(15.5f,15.5f,21f,21f) }
            "restore" -> {
                canvas.drawArc(4f, 5f, 20f, 21f, 180f, 220f, false, pen)
                line(4f, 7f, 4f, 13f, 10f, 13f)
            }
            "sync" -> {
                // Two equal, opposing arcs with clear gaps and tangent-aligned arrowheads.
                canvas.drawArc(4f,4f,20f,20f,205f,130f,false,pen)
                line(16.17f,6.75f,19.25f,8.62f,19.79f,5.06f)
                canvas.drawArc(4f,4f,20f,20f,25f,130f,false,pen)
                line(7.83f,17.25f,4.75f,15.38f,4.21f,18.94f)
            }
            "check" -> line(4f,12f,10f,18f,21f,6f)
            "pin", "pin-off" -> {
                canvas.save()
                canvas.rotate(38f, 12f, 12f)
                line(7f,4f,17f,4f)
                line(9f,4f,9f,9f,6f,13f,6f,15f,18f,15f,18f,13f,15f,9f,15f,4f)
                line(12f,15f,12f,22f)
                canvas.restore()
                if (name == "pin-off") line(3f,3f,21f,21f)
            }
            "share" -> {circle(18f,5f,2f);circle(6f,12f,2f);circle(18f,19f,2f);line(8f,11f,16f,6f);line(8f,13f,16f,18f)}
            "stop" -> { rect(5f,5f,19f,19f,1f) }
            "close" -> {line(5f,5f,19f,19f);line(19f,5f,5f,19f)}
            "devices" -> {rect(2f,4f,16f,16f,2f);line(7f,20f,11f,20f);line(9f,16f,9f,20f);rect(16f,9f,22f,20f,1f)}
            "history" -> { canvas.drawArc(3f,3f,21f,21f,200f,320f,false,pen);line(3f,3f,3f,9f,9f,9f);line(12f,7f,12f,12f,16f,14f) }
            "back" -> {line(15f,4f,7f,12f,15f,20f)}
            "copy" -> {rect(7f,7f,21f,21f,2f);line(4f,17f,3f,17f,3f,3f,17f,3f,17f,4f)}
            "qr" -> {rect(3f,3f,10f,10f);rect(14f,3f,21f,10f);rect(3f,14f,10f,21f);line(15f,15f,15f,21f,21f,21f,21f,15f)}
            else -> if (name.startsWith("filetype-")) {
                line(4f,2f,14f,2f,21f,8f,21f,22f,4f,22f,4f,2f)
                line(14f,2f,14f,8f,21f,8f)
                val kind = name.removePrefix("filetype-")
                when (kind) {
                    "video" -> line(9f,10f,17f,14f,9f,18f,9f,10f)
                    "audio" -> { line(10f,18f,10f,10f,17f,8f,17f,16f); line(6f,18f,10f,18f); line(13f,16f,17f,16f) }
                    "sheet" -> { rect(7f,10f,18f,19f);line(7f,13f,18f,13f);line(7f,16f,18f,16f);line(11f,10f,11f,19f);line(14f,10f,14f,19f) }
                    "image" -> { line(7f,18f,11f,13f,14f,16f,16f,14f,19f,18f);line(8f,10f,9f,10f) }
                    "file" -> { line(8f,12f,17f,12f);line(8f,16f,15f,16f) }
                    else -> {
                        val label = when(kind) { "archive" -> "ZIP"; "pdf" -> "PDF"; "document" -> "DOC"; "slides" -> "PPT"; "code" -> "</>"; "font" -> "Aa"; "app" -> "APP"; else -> "TXT" }
                        pen.style = Paint.Style.FILL
                        pen.typeface = android.graphics.Typeface.DEFAULT_BOLD
                        pen.textAlign = Paint.Align.CENTER
                        // Center in the page body below the fold, with a safe
                        // inset from the outline even for wider labels like DOC.
                        pen.textSize = 6.7f
                        val labelWidth = pen.measureText(label)
                        if (labelWidth > 13.5f) pen.textSize *= 13.5f / labelWidth
                        val metrics = pen.fontMetrics
                        val baseline = 15f - (metrics.ascent + metrics.descent) / 2f
                        canvas.drawText(label, 12.5f, baseline, pen)
                        pen.style = Paint.Style.STROKE
                    }
                }
            } else circle(12f,12f,6f)
        }
        canvas.restore()
    }
}
