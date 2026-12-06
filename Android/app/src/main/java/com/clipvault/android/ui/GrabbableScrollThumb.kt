package com.clipvault.android.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils

/** Animate inside a fixed overlay slot; never change content padding or row widths. */
internal class GrabbableScrollThumb(private val color: Int, private val density: Float,
                                   private val arabic: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pill = RectF()
    private var opacity = 255
    var dragProgress = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val width = ((3f + 4f * dragProgress) * density).coerceAtMost(bounds.width().toFloat())
        val inset = .5f * density
        val left = if (arabic) bounds.left + inset else bounds.right - inset - width
        pill.set(left, bounds.top.toFloat(), left + width, bounds.bottom.toFloat())
        paint.color = ColorUtils.setAlphaComponent(color, ((200 + 55 * dragProgress) * opacity / 255).toInt())
        canvas.drawRoundRect(pill, width / 2, width / 2, paint)
        // Grip marks become legible as the thumb widens, without adding a handle
        // outside the existing edge gutter.
        if (dragProgress > .15f && pill.height() >= 12f * density) {
            paint.color = ColorUtils.setAlphaComponent(if (android.graphics.Color.luminance(color) > .45f)
                android.graphics.Color.BLACK else android.graphics.Color.WHITE,
                (opacity * .7f * dragProgress).toInt())
            for (offset in -1..1) {
                val y = pill.centerY() + offset * 3f * density
                canvas.drawRoundRect(pill.centerX() - 1.2f * density, y - .5f * density,
                    pill.centerX() + 1.2f * density, y + .5f * density, .5f * density, .5f * density, paint)
            }
        }
    }
    override fun setAlpha(alpha: Int) { opacity = alpha; invalidateSelf() }
    override fun getAlpha() = opacity
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Suppress("DEPRECATION")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth() = (8 * density).toInt().coerceAtLeast(2)
    override fun getIntrinsicHeight() = (16 * density).toInt().coerceAtLeast(2)
}
