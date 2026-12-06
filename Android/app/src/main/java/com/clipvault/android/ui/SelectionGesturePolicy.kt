package com.clipvault.android.ui

/**
 * Intent arbitration for touch gestures. A normal swipe must remain a ScrollView
 * gesture even if there is an active selection. Drag selection requires an
 * already-armed long press, never mere vertical motion.
 */
internal object SelectionGesturePolicy {
    fun beginDragSelection(armedByLongPress: Boolean, hasItem: Boolean,
                           alreadyDragging: Boolean, distancePx: Float, thresholdPx: Float): Boolean =
        armedByLongPress && hasItem && !alreadyDragging && distancePx > thresholdPx

    fun consumeMoveForDragSelection(dragSelecting: Boolean): Boolean = dragSelecting
}
