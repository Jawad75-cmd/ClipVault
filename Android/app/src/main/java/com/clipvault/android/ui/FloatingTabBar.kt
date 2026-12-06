package com.clipvault.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout

/** One moving backdrop; tab contents and their existing press animations stay independent. */
internal class FloatingTabBar(context: Context, private val indicator: Drawable) : LinearLayout(context) {
    private val cells = linkedMapOf<String, View>()
    private val position = RectF()
    private val target = RectF()
    private var selectedId: String? = null
    private var motion: ValueAnimator? = null
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    fun registerTab(id: String, cell: View) { cells[id] = cell }

    fun selectTab(id: String, animate: Boolean = true) {
        selectedId = id
        placeIndicator(animate)
    }

    private fun placeIndicator(animate: Boolean) {
        val cell = cells[selectedId] ?: return
        if (cell.width <= 0 || cell.height <= 0) return
        val next = RectF(cell.left.toFloat(), cell.top.toFloat(), cell.right.toFloat(), cell.bottom.toFloat())
        if (target == next && !position.isEmpty) return
        motion?.cancel()
        motion = null
        target.set(next)
        if (!animate || position.isEmpty || !ValueAnimator.areAnimatorsEnabled()) {
            position.set(target)
            invalidate()
            return
        }
        val from = RectF(position)
        motion = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 230L
            interpolator = PathInterpolator(.2f, 0f, 0f, 1f)
            addUpdateListener { animation ->
                val t = animation.animatedValue as Float
                position.set(from.left + (next.left - from.left) * t,
                    from.top + (next.top - from.top) * t,
                    from.right + (next.right - from.right) * t,
                    from.bottom + (next.bottom - from.bottom) * t)
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val referenceWidth = (resources.displayMetrics.widthPixels * .76f).toInt().coerceAtLeast(dp(304))
        val width = minOf(MeasureSpec.getSize(widthMeasureSpec), dp(360), referenceWidth)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        placeIndicator(false)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!position.isEmpty) {
            canvas.save()
            canvas.translate(position.left, position.top)
            indicator.setBounds(0, 0, position.width().toInt(), position.height().toInt())
            indicator.draw(canvas)
            canvas.restore()
        }
        super.dispatchDraw(canvas)
    }

    override fun onDetachedFromWindow() {
        motion?.cancel()
        motion = null
        super.onDetachedFromWindow()
    }
}
