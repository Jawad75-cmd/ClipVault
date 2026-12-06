package com.clipvault.android.ui

import android.content.Context
import android.graphics.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView

internal class ZoomPictureView(context: Context) : ImageView(context) {
    private val transform = Matrix()
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onDoubleTap(event: MotionEvent): Boolean {
            zoomAt(if (zoom > 1f) 1f else 2.5f, event.x, event.y)
            return true
        }
        override fun onScroll(first: MotionEvent?, current: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!pinch.isInProgress && current.pointerCount == 1) {
                offsetX -= dx
                offsetY -= dy
                updateMatrix()
            }
            return true
        }
    })

    init { scaleType = ScaleType.MATRIX }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateMatrix()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    private fun zoomAt(target: Float, x: Float, y: Float) {
        val next = target.coerceIn(1f, 5f)
        val ratio = next / zoom
        offsetX = (offsetX - (x - width / 2f)) * ratio + x - width / 2f
        offsetY = (offsetY - (y - height / 2f)) * ratio + y - height / 2f
        zoom = next
        updateMatrix()
    }

    private fun updateMatrix() {
        val image = drawable ?: return
        if (width <= 0 || height <= 0 || image.intrinsicWidth <= 0 || image.intrinsicHeight <= 0) return
        val scale = minOf(width.toFloat() / image.intrinsicWidth, height.toFloat() / image.intrinsicHeight) * zoom
        val extraX = (image.intrinsicWidth * scale - width) / 2f
        val extraY = (image.intrinsicHeight * scale - height) / 2f
        offsetX = offsetX.coerceIn(-extraX.coerceAtLeast(0f), extraX.coerceAtLeast(0f))
        offsetY = offsetY.coerceIn(-extraY.coerceAtLeast(0f), extraY.coerceAtLeast(0f))
        transform.setScale(scale, scale)
        transform.postTranslate(offsetX - extraX, offsetY - extraY)
        imageMatrix = transform
    }
}
