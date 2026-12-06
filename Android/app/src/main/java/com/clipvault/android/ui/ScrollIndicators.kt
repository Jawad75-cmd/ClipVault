package com.clipvault.android.ui

import android.animation.ValueAnimator
import android.graphics.Rect
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import android.os.Build
import android.view.View
import android.widget.ScrollView

object ScrollIndicators {
    // Controllers hold weak views so retained page caches do not leak an Activity.
    private val controllers = WeakHashMap<ScrollView, DragController>()
    private var active: DragController? = null

    /** Activity calls this before its list selection/page-swipe recognizers. */
    fun dispatchTouch(event: MotionEvent, owner: View): Boolean {
        active?.let { controller ->
            controller.move(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                controller.finish()
                active = null
            }
            return true
        }
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return false
        // Prefer nested transfer lists over an outer page scroll surface.
        val candidates = controllers.entries.mapNotNull { (view, controller) ->
            if (view.isShown && view.isAttachedToWindow && view.windowToken == owner.windowToken)
                view to controller else null
        }.sortedByDescending { (view, _) ->
            var depth = 0
            var parent = view.parent
            while (parent != null) { depth++; parent = parent.parent }
            depth
        }
        for ((_, controller) in candidates) if (controller.begin(event)) {
            active = controller
            return true
        }
        return false
    }

    fun cancelDrag() {
        active?.finish()
        active = null
    }

    private class DragController(scroll: ScrollView, private val arabic: Boolean,
                                 private val thumb: GrabbableScrollThumb?) {
        private val view = WeakReference(scroll)
        private val location = IntArray(2)
        private val visible = Rect()
        private var pointer = -1
        private var grabFraction = .5f
        private var feedback: ValueAnimator? = null
        private var feedbackVersion = 0
        private var dragProgress = 0f
        private val density = scroll.resources.displayMetrics.density
        private fun range(scroll: ScrollView): Int {
            val child = scroll.getChildAt(0) ?: return 0
            val margins = child.layoutParams as? ViewGroup.MarginLayoutParams
            return (child.height + (margins?.topMargin ?: 0) + (margins?.bottomMargin ?: 0) -
                (scroll.height - scroll.paddingTop - scroll.paddingBottom)).coerceAtLeast(0)
        }
        private fun thumbHeight(scroll: ScrollView, range: Int): Float {
            val track = (scroll.height - scroll.paddingTop - scroll.paddingBottom).toFloat()
            return maxOf(scroll.scrollBarSize * 2f, track * track / (track + range)).coerceAtMost(track)
        }
        private fun feedback(pressed: Boolean) {
            val version = ++feedbackVersion
            feedback?.cancel()
            feedback = ValueAnimator.ofFloat(dragProgress, if (pressed) 1f else 0f).apply {
                duration = if (ValueAnimator.areAnimatorsEnabled()) 160L else 0L
                interpolator = PathInterpolator(.2f, 0f, 0f, 1f)
                addUpdateListener {
                    dragProgress = it.animatedValue as Float
                    thumb?.dragProgress = dragProgress
                    // API 26–28 cannot install a custom thumb through the public
                    // API; the native scrollbar still grows within overlay mode.
                    if (thumb == null) view.get()?.scrollBarSize = ((3f + 3f * dragProgress) * density).toInt().coerceAtLeast(2)
                    view.get()?.invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (version == feedbackVersion && !pressed && pointer < 0)
                            view.get()?.isScrollbarFadingEnabled = true
                    }
                })
                start()
            }
        }
        fun begin(event: MotionEvent): Boolean {
            val scroll = view.get() ?: return false
            val range = range(scroll)
            if (!scroll.isEnabled || range <= 0 || !scroll.getGlobalVisibleRect(visible) ||
                !visible.contains(event.rawX.toInt(), event.rawY.toInt())) return false
            scroll.getLocationOnScreen(location)
            val x = event.rawX - location[0]
            val y = event.rawY - location[1]
            val edge = 22f * density
            if (if (arabic) x > edge else x < scroll.width - edge) return false
            val height = thumbHeight(scroll, range)
            val travel = scroll.height - scroll.paddingTop - scroll.paddingBottom - height
            if (travel <= 0f) return false
            val top = scroll.paddingTop + travel * scroll.scrollY.coerceIn(0, range) / range
            val hitSlop = 12f * density
            if (y < top - hitSlop || y > top + height + hitSlop) return false
            pointer = event.getPointerId(0)
            grabFraction = ((y - top) / height).coerceIn(0f, 1f)
            scroll.fling(0)
            scroll.parent?.requestDisallowInterceptTouchEvent(true)
            scroll.isScrollbarFadingEnabled = false
            feedback(true)
            return true
        }
        fun move(event: MotionEvent) {
            val scroll = view.get() ?: return
            if (event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.getPointerId(event.actionIndex) == pointer)
                pointer = -1 // Consume the remainder; do not hand half a gesture to item selection.
            if (event.actionMasked != MotionEvent.ACTION_MOVE || pointer < 0) return
            val index = event.findPointerIndex(pointer)
            if (index < 0) return
            val range = range(scroll)
            val height = thumbHeight(scroll, range)
            val travel = scroll.height - scroll.paddingTop - scroll.paddingBottom - height
            if (range <= 0 || travel <= 0f) return
            scroll.getLocationOnScreen(location)
            val y = event.rawY + event.getY(index) - event.y - location[1]
            val fraction = ((y - scroll.paddingTop - grabFraction * height) / travel).coerceIn(0f, 1f)
            scroll.scrollTo(scroll.scrollX, (range * fraction).toInt())
        }
        fun finish() {
            pointer = -1
            view.get()?.let { scroll ->
                scroll.parent?.requestDisallowInterceptTouchEvent(false)
                // Keep the shrinking thumb visible until its release finishes.
                feedback(false)
                scroll.invalidate()
            }
        }
    }

    fun apply(scroll: ScrollView, arabic: Boolean, color: Int) {
        val density = scroll.resources.displayMetrics.density
        scroll.isVerticalScrollBarEnabled = true
        scroll.isHorizontalScrollBarEnabled = false
        scroll.scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        scroll.verticalScrollbarPosition = if (arabic) View.SCROLLBAR_POSITION_LEFT else View.SCROLLBAR_POSITION_RIGHT
        scroll.scrollBarSize = (3 * density).toInt().coerceAtLeast(2)
        scroll.isScrollbarFadingEnabled = true
        scroll.scrollBarDefaultDelayBeforeFade = 1000
        scroll.scrollBarFadeDuration = 220
        val thumb = if (Build.VERSION.SDK_INT >= 29) GrabbableScrollThumb(color, density, arabic).also {
            // Constant native bounds; only the drawing grows from 3 to 7 dp.
            scroll.scrollBarSize = (8 * density).toInt().coerceAtLeast(2)
            scroll.verticalScrollbarThumbDrawable = it
        } else null
        controllers[scroll] = DragController(scroll, arabic, thumb)
    }
}
